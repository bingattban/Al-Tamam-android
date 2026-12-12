"""Interactive, synthetic-only HTTPS acceptance of the expanded leave policy.

Creates baseline and restored test sessions, and asks the operator to apply
and restore a separately approved leave scenario. Never writes application data or configures Auth.
Use only on the exact replacement staging project and with an external timeout.
"""
import argparse
import getpass
import sys

from cloud_pilot_auth_read_review import decode, get_json, verify as review_reads
from cloud_pilot_auth_session_review import (
    PASSWORD, REFRESH, LOGOUT, post, session, validate_inputs, identity, revoked_reads,
)
from cloud_pilot_bootstrap import private_bytes
from cloud_pilot_bound_gateway_rehearsal import PROJECT_REF
from cloud_pilot_admin_binding_review import ORG, CANDIDATES
from cloud_pilot_plan import require
from jwks_https import HttpsJwksSource
from jwt_verifier import RotatingJwtVerifier

DENIAL = 'الحساب غير مؤهل للدخول: تحقق من الإجازة المعتمدة وربط الفرد'
FOREIGN_ORG = 'e429d37c-7fa6-4eef-9ef7-4ce7c62b01e8'
FOREIGN_EMPLOYEE = 'c95134c9-07b1-4f9b-a263-554b7f95c763'
SUPERVISOR_EMPLOYEE = 'c819ef6c-3d26-4ceb-9a40-5d1c3cb1611f'


def validate_fixture(fixture, project_ref, email, password):
    validate_inputs(fixture, project_ref, email, password)
    require(project_ref == PROJECT_REF and fixture['organization_id'] == ORG
            and fixture['foreign_organization_id'] == FOREIGN_ORG
            and fixture['foreign_employee_id'] == FOREIGN_EMPLOYEE
            and fixture['role'] in ('admin', 'supervisor')
            and fixture['allowed_employee_id'] == CANDIDATES['PILOT-ALLOW'])
    if fixture['role'] == 'supervisor':
        require(fixture['denied_employee_id'] == CANDIDATES['PILOT-DENY'])


def denied(reply):
    status, body = reply
    # No generic password failure, rate limit or network error counts as proof.
    require(status == 403 and type(body) is dict
            and any(body.get(field) == DENIAL for field in ('message', 'msg', 'error_description'))
            and not any(field in body for field in ('access_token', 'refresh_token', 'session')))


def verify(fixture, project_ref, email, password, *, confirm_leave, confirm_restored,
           send=post, fetch=get_json, read_review=review_reads,
           verifier_factory=RotatingJwtVerifier, source_factory=HttpsJwksSource):
    validate_fixture(fixture, project_ref, email, password)
    host = project_ref + '.supabase.co'
    issuer = 'https://' + host + '/auth/v1'
    key = fixture['publishable_key']
    verifier = verifier_factory(issuer)
    verifier.refresh(source_factory(issuer))
    active = {}
    attempted = set()

    def accept(reply):
        access, refresh, sid = session(reply, fixture=fixture, email=email,
                                       issuer=issuer, verifier=verifier)
        active[sid] = access
        return access, refresh, sid

    def cleanup():
        clean = True
        for sid, access in active.items():
            if sid not in attempted:
                attempted.add(sid)
                try:
                    require(send(host, LOGOUT, key=key, token=access) == (204, None))
                except Exception:
                    clean = False
        require(clean)

    def require_denial(reply):
        if reply[0] == 200:
            # Revoke only an independently verified session if unexpectedly allowed.
            accept(reply)
        denied(reply)

    fields = {'email': email, 'password': password}
    try:
        access, refresh, sid = accept(send(host, PASSWORD, key=key, fields=fields))
        identity(fetch(host, '/auth/v1/user', key=key, token=access), fixture['user_id'], email)
        read_review(fixture, project_ref, access)
        require(confirm_leave() is True)
        # The old JWT must not expose any of the three synthetic primary employees.
        for employee in (CANDIDATES['PILOT-ALLOW'], CANDIDATES['PILOT-DENY'], SUPERVISOR_EMPLOYEE):
            blocked = dict(fixture, membership_visible=False, allowed_employee_id=None,
                           denied_employee_id=employee)
            read_review(blocked, project_ref, access)
        require_denial(send(host, REFRESH, key=key, fields={'refresh_token': refresh}))
        require_denial(send(host, PASSWORD, key=key, fields=fields))
        # Close the original verified session before testing a fresh login.
        cleanup()
        require(confirm_restored() is True)
        restored_access, _, restored_sid = accept(send(host, PASSWORD, key=key, fields=fields))
        require(restored_sid != sid)
        identity(fetch(host, '/auth/v1/user', key=key, token=restored_access), fixture['user_id'], email)
        read_review(fixture, project_ref, restored_access)
        # Restoring eligibility must not revive the explicitly logged-out session.
        revoked_reads(fixture, host, access, fetch=fetch, verifier=verifier,
                      issuer=issuer, session_id=sid)
    finally:
        cleanup()


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--staging-project-ref', required=True, choices=[PROJECT_REF])
    parser.add_argument('--private-directory', required=True)
    parser.add_argument('--confirm-approved-synthetic-leave-test', action='store_true', required=True)
    args = parser.parse_args(argv)
    try:
        require(sys.stdin.isatty())
        fixture = decode(private_bytes(args.private_directory, 'auth-read-review.json', 16384))
        email = getpass.getpass('Synthetic account email: ')
        password = getpass.getpass('Synthetic account password: ')
        def confirm():
            return input('After independently verifying approved leave is active for this account, type LEAVE: ') == 'LEAVE'
        def confirm_restored():
            return input('After independently verifying the approved leave fixture has been restored, type RESTORED: ') == 'RESTORED'
        verify(fixture, args.staging_project_ref, email, password,
               confirm_leave=confirm, confirm_restored=confirm_restored)
    except (Exception, KeyboardInterrupt):
        print('PILOT_LEAVE_HTTPS_REJECTED; REVIEW_SESSION_CLEANUP_AND_RESTORE_APPROVED_FIXTURE')
        return 1
    print('PILOT_LEAVE_HTTPS_MATCH; POST_LEAVE_LOGIN_MATCH; OLD_SESSION_READS_DENIED; OTHER_ROLES_AND_DATABASE_RESTORATION_NOT_INDEPENDENTLY_VERIFIED')
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
