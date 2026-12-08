"""Offline install and reverse plans for the disabled gateway with expanded leave.

Plans can persist changes if separately approved and executed. Never connects.
Only for the exact synthetic staging fixture, before gateway activation or writes.
"""
import argparse

from cloud_pilot_admin_binding_review import CANDIDATES
from cloud_pilot_admin_leave_install_plan import CANDIDATE, FUNCTION_OIDS, body_guard, definitions
from cloud_pilot_admin_leave_recovery_plan import installed_guard
from cloud_pilot_admin_leave_rehearsal import probe
from cloud_pilot_bound_gateway_rehearsal import PROJECT_REF, LOCK
from cloud_pilot_disabled_gateway_install_plan import ORIGINAL, DISABLED
from cloud_pilot_disabled_gateway_review import review_statements
from cloud_pilot_disabled_gateway_recovery_plan import RECOVERY_GUARD, recovery_statements
from cloud_pilot_leave_gateway_rehearsal import SNAPSHOT, MEMBERSHIP_CHECK
from pilot_execution_candidate import candidate_statements, FENCE_TABLE, MANAGED_CREATOR_PREFLIGHT


# The executor receives EXECUTE on require_active_role only. The other two
# policy functions and every non-ACL catalog field must remain unchanged.
POLICY_METADATA = f"""
do $policy_metadata$ begin
    if (select jsonb_agg(case when p.oid='at_private.require_active_role(uuid,uuid,uuid)'::regprocedure
                then to_jsonb(p)-'proacl' else to_jsonb(p) end order by p.oid)
         from pg_catalog.pg_proc p where p.oid in ({FUNCTION_OIDS}))
       is distinct from (select jsonb_agg(case when (item->>'oid')::oid=
                    'at_private.require_active_role(uuid,uuid,uuid)'::regprocedure
                then item-'proacl' else item end order by (item->>'oid')::oid)
           from jsonb_array_elements(current_setting('altamam.combined_metadata')::jsonb) item) then
        raise exception 'gateway changed leave policy metadata' using errcode='42501';
    end if;
end $policy_metadata$;
"""
ROLE_ACL = """
do $role_acl$ begin
    if not has_function_privilege('altamam_fence_executor',
            'at_private.require_active_role(uuid,uuid,uuid)','EXECUTE')
       or exists(select 1 from pg_catalog.pg_proc p,
          lateral pg_catalog.aclexplode(coalesce(p.proacl,pg_catalog.acldefault('f',p.proowner))) a
          where p.oid='at_private.require_active_role(uuid,uuid,uuid)'::regprocedure
            and a.grantee<>p.proowner
            and (a.grantee<>'altamam_fence_executor'::regrole::oid
                 or a.privilege_type<>'EXECUTE' or a.is_grantable))
       or has_function_privilege('altamam_fence_gateway',
           'at_private.require_active_role(uuid,uuid,uuid)','EXECUTE') then
        raise exception 'gateway leave role ACL mismatch' using errcode='42501';
    end if;
end $role_acl$;
"""
ORIGINAL_ROLE_ACL = """
do $original_role_acl$ begin
    if exists(select 1 from pg_catalog.pg_proc p,
         lateral pg_catalog.aclexplode(coalesce(p.proacl,pg_catalog.acldefault('f',p.proowner))) a
         where p.oid='at_private.require_active_role(uuid,uuid,uuid)'::regprocedure
           and a.grantee<>p.proowner) then
        raise exception 'original leave role ACL mismatch' using errcode='42501';
    end if;
end $original_role_acl$;
"""


def plan(project_ref, admin_user_id, employee_code, *, recover=False):
    installed = installed_guard(project_ref, admin_user_id, employee_code)
    policy = body_guard(definitions(CANDIDATE))
    # This guard is also checked before reverse DDL; the full installed
    # inventory is rechecked after removal, before any commit.
    marker = "do $installed_selection$"
    if installed.count(marker) != 1:
        raise ValueError("Reviewed installed selection guard changed")
    selection = installed[installed.index(marker):]
    if recover:
        changes = (
            *review_statements(), RECOVERY_GUARD, ROLE_ACL, selection, policy,
            SNAPSHOT, probe(""), MANAGED_CREATOR_PREFLIGHT, *recovery_statements(),
            installed, policy, ORIGINAL_ROLE_ACL, MEMBERSHIP_CHECK,
            POLICY_METADATA, probe(""),
        )
        status = "PILOT_LEAVE_GATEWAY_RECOVERY_PLAN_PASS"
    else:
        candidate = candidate_statements(managed_auth=True)
        if candidate.count(ORIGINAL) != 1:
            raise ValueError("Reviewed disabled login statement changed")
        disabled = tuple(DISABLED if item == ORIGINAL else item for item in candidate)
        changes = (
            installed, policy, ORIGINAL_ROLE_ACL, SNAPSHOT, probe(""),
            *disabled, *review_statements(), RECOVERY_GUARD, ROLE_ACL,
            selection, policy, MEMBERSHIP_CHECK, POLICY_METADATA, probe(""),
        )
        status = "PILOT_LEAVE_GATEWAY_INSTALL_PLAN_PASS"
    statements = (
        'begin', 'set transaction isolation level serializable',
        "set local lock_timeout='5s'", "set local statement_timeout='30s'",
        LOCK, f'lock table {FENCE_TABLE} in share mode nowait',
        *changes, f"select '{status}' as status", 'commit',
    )
    return ('-- REVIEW ONLY; NOT APPROVED FOR EXECUTION: ' + PROJECT_REF + '.supabase.co\n'
            '-- Requires approved selection, verified staging, stopped access and no gateway use.\n'
            '-- Would persist changes. Never enable login or use on production.\n'
            + '\n\n'.join(item.strip().rstrip(';') + ';' for item in statements) + '\n')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--staging-project-ref', required=True, choices=[PROJECT_REF])
    parser.add_argument('--admin-user-id', required=True)
    parser.add_argument('--employee-code', required=True, choices=sorted(CANDIDATES))
    parser.add_argument('--operation', required=True, choices=['install-disabled', 'recover-disabled'])
    parser.add_argument('--confirm-plan-review', required=True, action='store_true')
    args = parser.parse_args()
    try:
        print(plan(args.staging_project_ref, args.admin_user_id, args.employee_code,
                   recover=args.operation == 'recover-disabled'), end='')
    except ValueError as exc:
        parser.error(str(exc))


if __name__ == '__main__':
    main()
