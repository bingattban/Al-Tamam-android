"""Generate a rollback-only gateway candidate rehearsal after pilot role binding.

No network connection, credentials or permanent installation mode.
The operator must independently verify the approved staging project.
"""
import argparse
from pathlib import Path

from cloud_pilot_gateway_rehearsal import PROJECT_REF
from pilot_execution_candidate import (
    MANAGED_AUTH_PREFLIGHT, MANAGED_CREATOR_PREFLIGHT, candidate_statements,
)

PREFLIGHT = Path(__file__).resolve().with_name('cloud_pilot_bound_gateway_preflight.sql')
LOCK = ('lock table public.at_organizations, public.at_shifts, public.at_employees, '
        'public.at_memberships, public.at_supervisor_scope, public.at_attendance, '
        'public.at_leave_permission_grants, public.at_leave_permission_members in share mode nowait')
POSTFLIGHT = """
do $bound_postflight$ begin
    if (select count(*) from public.at_memberships)<>3
       or (select count(*) from public.at_supervisor_scope)<>1
       or exists(select 1 from public.at_attendance)
       or exists(select 1 from public.at_leave_permission_grants)
       or exists(select 1 from public.at_leave_permission_members)
       or (select count(*) from auth.users)<>3 then
        raise exception 'bound pilot inventory changed';
    end if;
end $bound_postflight$
"""


def bound_guard():
    source = PREFLIGHT.read_text(encoding='utf-8')
    start = 'do $guard$'
    end = "select 'BOUND_GATEWAY_PREFLIGHT_PASS_ONLY'"
    if (source.count(end) != 1 or not source.strip().endswith('rollback;')
            or start not in source):
        raise ValueError('Bound pilot preflight structure changed')
    guard = source[source.index(start):source.index(end)].strip()
    if (MANAGED_AUTH_PREFLIGHT.strip() not in guard
            or MANAGED_CREATOR_PREFLIGHT.strip() not in guard):
        raise ValueError('Managed gateway preflight changed')
    return guard


def rehearsal_sql(project_ref):
    if project_ref != PROJECT_REF:
        raise ValueError('Replacement staging project only')
    statements = (
        'begin',
        'set transaction isolation level serializable',
        "set local lock_timeout = '5s'",
        "set local statement_timeout = '30s'",
        LOCK,
        bound_guard(),
        *candidate_statements(managed_auth=True),
        POSTFLIGHT,
        "select 'BOUND_GATEWAY_REHEARSAL_PASS_ROLLBACK_ONLY' as status, 3 as memberships",
        'rollback',
    )
    return ('-- REVIEW ONLY: ' + PROJECT_REF + '.supabase.co\n'
            '-- Execute in one direct session; mandatory rollback.\n'
            + '\n\n'.join(s.strip().rstrip(';')+';' for s in statements) + '\n')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--staging-project-ref', required=True, choices=[PROJECT_REF])
    parser.add_argument('--confirm-rollback-only', action='store_true', required=True)
    args = parser.parse_args()
    print(rehearsal_sql(args.staging_project_ref), end='')


if __name__ == '__main__':
    main()
