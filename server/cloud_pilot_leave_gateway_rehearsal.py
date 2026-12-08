"""Rehearse the disabled gateway with the installed expanded leave policy.

Offline generator, exact staging fixture only, mandatory rollback. No host
connection, live Auth configuration, login enablement or lasting changes.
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
from pilot_execution_candidate import candidate_statements, FENCE_TABLE, MANAGED_CREATOR_PREFLIGHT


SNAPSHOT = f"""
do $snapshot$ begin
    perform set_config('altamam.combined_memberships',
        (select jsonb_agg(to_jsonb(m) order by user_id)::text from public.at_memberships m), true);
    perform set_config('altamam.combined_metadata',
        (select jsonb_agg(to_jsonb(p) order by p.oid)::text from pg_catalog.pg_proc p
         where p.oid in ({FUNCTION_OIDS})), true);
    perform set_config('altamam.leave_probe_actors',
        (select jsonb_object_agg(role,user_id)::text from public.at_memberships), true);
end $snapshot$;
"""
MEMBERSHIP_CHECK = """
do $membership_check$ begin
    if (select jsonb_agg(to_jsonb(m) order by user_id) from public.at_memberships m)
        is distinct from current_setting('altamam.combined_memberships')::jsonb then
        raise exception 'combined rehearsal changed memberships' using errcode='42501';
    end if;
end $membership_check$;
"""
RESTORED_CHECK = f"""
do $restored_check$ begin
    if (select jsonb_agg(to_jsonb(p) order by p.oid) from pg_catalog.pg_proc p
         where p.oid in ({FUNCTION_OIDS}))
        is distinct from current_setting('altamam.combined_metadata')::jsonb then
        raise exception 'combined rehearsal did not restore policy metadata' using errcode='42501';
    end if;
end $restored_check$;
"""


def rehearsal_sql(project_ref, admin_user_id, employee_code):
    installed = installed_guard(project_ref, admin_user_id, employee_code)
    policy = body_guard(definitions(CANDIDATE))
    candidate = candidate_statements(managed_auth=True)
    if candidate.count(ORIGINAL) != 1:
        raise ValueError("Reviewed disabled login statement changed")
    disabled = tuple(DISABLED if item == ORIGINAL else item for item in candidate)
    statements = (
        'begin', 'set transaction isolation level serializable',
        "set local lock_timeout='5s'", "set local statement_timeout='30s'",
        LOCK, f'lock table {FENCE_TABLE} in share mode nowait',
        installed, policy, SNAPSHOT, probe(""),
        *disabled, *review_statements(),
        policy, MEMBERSHIP_CHECK, probe(""),
        MANAGED_CREATOR_PREFLIGHT, RECOVERY_GUARD, *recovery_statements(),
        installed, policy, MEMBERSHIP_CHECK, RESTORED_CHECK, probe(""),
        "select 'PILOT_LEAVE_DISABLED_GATEWAY_REHEARSAL_PASS_ROLLBACK_ONLY' as status, 18 as hook_checks",
        'rollback',
    )
    return ('-- REVIEW ONLY: ' + PROJECT_REF + '.supabase.co\n'
            '-- Requires exact installed leave policy; never enable login or commit.\n'
            + '\n\n'.join(item.strip().rstrip(';') + ';' for item in statements) + '\n')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--staging-project-ref', required=True, choices=[PROJECT_REF])
    parser.add_argument('--admin-user-id', required=True)
    parser.add_argument('--employee-code', required=True, choices=sorted(CANDIDATES))
    parser.add_argument('--confirm-rollback-only', required=True, action='store_true')
    args = parser.parse_args()
    try:
        print(rehearsal_sql(args.staging_project_ref, args.admin_user_id, args.employee_code), end='')
    except ValueError as exc:
        parser.error(str(exc))


if __name__ == '__main__':
    main()
