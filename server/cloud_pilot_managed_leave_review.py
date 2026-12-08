"""Explicit managed-owner SQL review mode for the exact synthetic staging project.

Supabase's postgres role cannot necessarily SET ROLE supabase_auth_admin.
Preserve the reviewed SQL plans and their default stronger role probes.
This alternative checks the owner and exact hook ACL, then calls the function
as its owner. It does NOT verify Auth role execution or hosted token issuance.
Never automatically fall back. No network, credentials or execution.
"""
import argparse

from cloud_pilot_admin_binding_review import CANDIDATES
from cloud_pilot_admin_leave_rehearsal import probe, selected_rehearsal_sql
from cloud_pilot_admin_leave_install_plan import install_plan
from cloud_pilot_admin_leave_recovery_plan import recovery_plan
from cloud_pilot_installed_leave_review import review_sql
from cloud_pilot_leave_gateway_rehearsal import rehearsal_sql as gateway_rehearsal
from cloud_pilot_leave_gateway_plan import plan as gateway_plan
from cloud_pilot_bound_gateway_rehearsal import PROJECT_REF

OWNER_GUARD = """
do $managed_hook_owner$
begin
    if session_user<>current_user
       or not exists(select 1 from pg_catalog.pg_proc p
          where p.oid='at_access.block_supervisor_leave_token(jsonb)'::regprocedure
            and p.proowner=current_user::regrole::oid and p.prosecdef
            and not exists(select 1
                from pg_catalog.aclexplode(coalesce(p.proacl,pg_catalog.acldefault('f',p.proowner))) a
                where a.grantee<>p.proowner
                  and (a.grantee<>'supabase_auth_admin'::regrole::oid
                       or a.privilege_type<>'EXECUTE' or a.is_grantable)))
       or not has_schema_privilege('supabase_auth_admin','at_access','USAGE')
       or not has_function_privilege('supabase_auth_admin','at_access.block_supervisor_leave_token(jsonb)','EXECUTE')
       or has_function_privilege('supabase_auth_admin','at_access.block_supervisor_leave_token(jsonb)','EXECUTE WITH GRANT OPTION')
       or has_function_privilege('anon','at_access.block_supervisor_leave_token(jsonb)','EXECUTE')
       or has_function_privilege('authenticated','at_access.block_supervisor_leave_token(jsonb)','EXECUTE')
       or has_function_privilege('service_role','at_access.block_supervisor_leave_token(jsonb)','EXECUTE') then
        raise exception 'managed owner hook review rejected' using errcode='42501';
    end if;
end $managed_hook_owner$;
""".strip()

# The original plans remain unchanged; exact reviewed probe blocks are the
# only substitutions. Counts and status labels prevent accidental drift.
OPERATIONS = {
    'rehearse-leave': (selected_rehearsal_sql, 10, 'PILOT_ADMIN_LEAVE_REHEARSAL_PASS_ROLLBACK_ONLY', 'rollback;'),
    'install-leave': (install_plan, 1, 'PILOT_ADMIN_LEAVE_INSTALL_PLAN_PASS', 'commit;'),
    'review-leave': (review_sql, 1, 'PILOT_INSTALLED_LEAVE_REVIEW_PASS_ONLY', 'rollback;'),
    'recover-leave': (recovery_plan, 1, 'PILOT_ADMIN_LEAVE_RECOVERY_PLAN_PASS', 'commit;'),
    'rehearse-gateway': (gateway_rehearsal, 3, 'PILOT_LEAVE_DISABLED_GATEWAY_REHEARSAL_PASS_ROLLBACK_ONLY', 'rollback;'),
    'install-disabled-gateway': (gateway_plan, 2, 'PILOT_LEAVE_GATEWAY_INSTALL_PLAN_PASS', 'commit;'),
    'recover-disabled-gateway': (lambda *args: gateway_plan(*args, recover=True), 2,
                                 'PILOT_LEAVE_GATEWAY_RECOVERY_PLAN_PASS', 'commit;'),
}


def managed_sql(operation, project_ref, admin_user_id, employee_code):
    if operation not in OPERATIONS:
        raise ValueError('Unknown reviewed operation')
    generator, count, status, terminal = OPERATIONS[operation]
    source = generator(project_ref, admin_user_id, employee_code)
    if (not source.strip().endswith(terminal)
            or source.count('set local role supabase_auth_admin;') != count
            or source.count("'" + status + "'") != 1):
        raise ValueError('Reviewed plan structure changed')
    replaced = 0
    for blocked in ('', 'admin', 'supervisor', 'admin,supervisor'):
        original = probe(blocked).strip()
        prefix, suffix = 'set local role supabase_auth_admin;\n', '\nreset role;'
        if not original.startswith(prefix) or not original.endswith(suffix):
            raise ValueError('Reviewed probe structure changed')
        replacement = OWNER_GUARD + '\n' + original[len(prefix):-len(suffix)]
        found = source.count(original)
        source = source.replace(original, replacement)
        replaced += found
    if replaced != count or 'set local role supabase_auth_admin;' in source:
        raise ValueError('Reviewed probe count changed')
    return ('-- MANAGED OWNER ONLY: no Auth role execution or real token issuance verified.\n'
            '-- No authorization to execute or commit. Independently verify the selected staging project.\n'
            + source.replace("'" + status + "'", "'" + status + "_OWNER_ONLY'"))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--staging-project-ref', required=True, choices=[PROJECT_REF])
    parser.add_argument('--admin-user-id', required=True)
    parser.add_argument('--employee-code', required=True, choices=sorted(CANDIDATES))
    parser.add_argument('--operation', required=True, choices=sorted(OPERATIONS))
    parser.add_argument('--confirm-owner-only-review', required=True, action='store_true')
    args = parser.parse_args()
    try:
        print(managed_sql(args.operation, args.staging_project_ref, args.admin_user_id,
                          args.employee_code), end='')
    except ValueError as exc:
        parser.error(str(exc))


if __name__ == '__main__':
    main()
