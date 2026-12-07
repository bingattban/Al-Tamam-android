"""Review-only reverse plan for the never-activated disabled staging gateway.

No database connection or automatic execution. Do not use for a live gateway,
on production, or after any fence writes. An independent approval is required.
All removals are explicit and restrictive; unexpected dependencies abort.
"""
import argparse

from cloud_pilot_bound_gateway_rehearsal import PROJECT_REF, LOCK, bound_guard
from cloud_pilot_disabled_gateway_review import review_statements
from pilot_execution_candidate import (
    LOGIN, EXECUTOR, SCHEMA, NORMAL, OVERRIDE, SESSION_LOCK, LOCK_TABLES,
    FENCE_TABLE, DEPENDENCIES, MANAGED_CREATOR_PREFLIGHT,
    MANAGED_CREATOR_ENABLE, MANAGED_CREATOR_DISABLE,
)

RECOVERY_GUARD = """
do $recovery$
begin
    if exists(select 1 from at_private.attendance_operation_fences)
       or exists (
           select 1 from pg_catalog.pg_auth_members m
           join pg_catalog.pg_roles r on r.oid=m.roleid
           where r.rolname in ('altamam_fence_gateway','altamam_fence_executor')
             and (m.member<>current_user::regrole::oid
                  or not m.admin_option or m.inherit_option or m.set_option)
       ) then
        raise exception 'disabled gateway recovery requires unused and unshared roles' using errcode='42501';
    end if;
end $recovery$
"""


def recovery_statements():
    statements = [
        MANAGED_CREATOR_ENABLE,
        f'set local role {EXECUTOR}',
        f'drop function {NORMAL} restrict',
        f'drop function {OVERRIDE} restrict',
        'reset role',
        MANAGED_CREATOR_DISABLE,
        f'drop schema {SCHEMA} restrict',
        f'alter function {SESSION_LOCK} security invoker',
    ]
    for fn in DEPENDENCIES:
        statements.append(f'revoke execute on function {fn} from {EXECUTOR} restrict')
    for table in LOCK_TABLES:
        for policy in ('pilot_executor_select', 'pilot_executor_lock', 'pilot_executor_no_update'):
            statements.append(f'drop policy {policy} on {table}')
        statements.append(f'revoke select,update on {table} from {EXECUTOR} restrict')
    for policy in ('pilot_executor_select', 'pilot_executor_insert'):
        statements.append(f'drop policy {policy} on {FENCE_TABLE}')
    statements.extend((
        f'revoke select,insert on {FENCE_TABLE} from {EXECUTOR} restrict',
        f'revoke usage on schema public,at_private from {EXECUTOR} restrict',
        f'drop role {LOGIN},{EXECUTOR}',
    ))
    return tuple(statements)


def recovery_plan(project_ref):
    if project_ref != PROJECT_REF:
        raise ValueError('Replacement staging project only')
    statements = (
        'begin',
        'set transaction isolation level serializable',
        "set local lock_timeout = '5s'",
        "set local statement_timeout = '30s'",
        LOCK,
        f'lock table {FENCE_TABLE} in share mode nowait',
        MANAGED_CREATOR_PREFLIGHT,
        *review_statements(),
        RECOVERY_GUARD,
        *recovery_statements(),
        bound_guard(),
        "select 'DISABLED_GATEWAY_RECOVERY_PLAN_POSTFLIGHT_PASS' as status",
        'commit',
    )
    return ('-- REVIEW ONLY; NOT APPROVED FOR EXECUTION: ' + PROJECT_REF + '.supabase.co\n'
            '-- Never-activated disabled gateway only; no data or broad cleanup.\n'
            + '\n\n'.join(s.strip().rstrip(';')+';' for s in statements) + '\n')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--staging-project-ref', required=True, choices=[PROJECT_REF])
    parser.add_argument('--confirm-recovery-plan-review', action='store_true', required=True)
    args = parser.parse_args()
    print(recovery_plan(args.staging_project_ref), end='')


if __name__ == '__main__':
    main()
