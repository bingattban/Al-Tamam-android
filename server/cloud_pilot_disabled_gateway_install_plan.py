"""Offline plan for a disabled gateway installation on dedicated staging only.

Never connects or applies SQL. The gateway remains NOLOGIN with no password.
A separately approved host and real Auth acceptance are prerequisites for any
hosted installation. Enabling the gateway is explicitly outside this plan.
"""
import argparse
from cloud_pilot_bound_gateway_rehearsal import PROJECT_REF, LOCK, bound_guard, POSTFLIGHT
from pilot_execution_candidate import LOGIN, EXECUTOR, candidate_statements

ORIGINAL = f'create role {LOGIN} login noinherit nosuperuser nocreatedb nocreaterole noreplication nobypassrls'
DISABLED = f'create role {LOGIN} nologin noinherit nosuperuser nocreatedb nocreaterole noreplication nobypassrls'
DISABLED_POSTFLIGHT = """
do $disabled$ begin
    if (select count(*) from pg_catalog.pg_roles
        where rolname in ('altamam_fence_gateway','altamam_fence_executor')
          and not rolcanlogin and not rolinherit and not rolsuper
          and not rolcreaterole and not rolcreatedb and not rolreplication
          and not rolbypassrls) <> 2
       or pg_catalog.pg_has_role('altamam_fence_gateway','altamam_fence_executor','MEMBER')
       or exists (
           select 1 from pg_catalog.pg_auth_members m
           join pg_catalog.pg_roles r on r.oid=m.member
           where r.rolname in ('altamam_fence_gateway','altamam_fence_executor')
       ) then
        raise exception 'disabled gateway role boundary rejected' using errcode='42501';
    end if;
end $disabled$
"""


def disabled_install_plan(project_ref):
    if project_ref != PROJECT_REF:
        raise ValueError('Replacement staging project only')
    candidate = candidate_statements(managed_auth=True)
    if candidate.count(ORIGINAL) != 1:
        raise ValueError('Reviewed login creation statement changed')
    disabled_candidate = tuple(DISABLED if s == ORIGINAL else s for s in candidate)
    statements = (
        'begin',
        'set transaction isolation level serializable',
        "set local lock_timeout = '5s'",
        "set local statement_timeout = '30s'",
        LOCK,
        bound_guard(),
        *disabled_candidate,
        POSTFLIGHT,
        DISABLED_POSTFLIGHT,
        "select 'DISABLED_GATEWAY_INSTALL_PLAN_POSTFLIGHT_PASS' as status",
        'commit',
    )
    return ('-- REVIEW ONLY; NOT APPROVED FOR EXECUTION: ' + PROJECT_REF + '.supabase.co\n'
            '-- No credentials or enabled login. Review independently before any execution.\n'
            '-- The SQL would persist disabled objects if separately approved and executed.\n'
            + '\n\n'.join(s.strip().rstrip(';')+';' for s in statements) + '\n')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--staging-project-ref', required=True, choices=[PROJECT_REF])
    parser.add_argument('--confirm-disabled-plan-review', action='store_true', required=True)
    args = parser.parse_args()
    print(disabled_install_plan(args.staging_project_ref), end='')


if __name__ == '__main__':
    main()
