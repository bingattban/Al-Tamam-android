"""Generate a review-only, rollback-only SQL rehearsal for the new staging target.

No database connection, secrets, COMMIT mode or deployment authorization.
Run only after independently checking the dashboard project and SQL source.
"""
import argparse
from pilot_execution_candidate import candidate_statements

PROJECT_REF = 'mdsgceocupnlqawyfael'

# Independently observed synthetic fixture, not a general database identity proof.
# Require pre-Auth staging; an operator must separately verify the actual host.
TARGET_GUARD = """
do $guard$
begin
    if current_database()<>'postgres' or current_user<>'postgres'
       or session_user<>current_user
       or (select count(*) from public.at_organizations)<>2
       or (select count(*) from public.at_employees)<>4
       or exists(select 1 from auth.users)
       or exists(select 1 from public.at_memberships)
       or exists(select 1 from pg_catalog.pg_roles where rolname in
          ('altamam_fence_gateway','altamam_fence_executor'))
       or pg_catalog.to_regnamespace('at_pilot_exec') is not null
       or not exists(select 1 from public.at_organizations where id='b6b6027f-2dcf-4d22-a148-3580042c2594' and name='ALTAMAM-PILOT-PRIMARY' and active)
       or not exists(select 1 from public.at_organizations where id='e429d37c-7fa6-4eef-9ef7-4ce7c62b01e8' and name='ALTAMAM-PILOT-FOREIGN' and active)
       or (select count(*) from public.at_employees e join (values
          ('b6b6027f-2dcf-4d22-a148-3580042c2594'::uuid,'1d716dd8-65d1-4f1d-a1a3-c0d2e5fc1d19'::uuid,'PILOT-ALLOW'),
          ('b6b6027f-2dcf-4d22-a148-3580042c2594'::uuid,'3f8203fc-d892-4898-88a9-d4cb829323fc'::uuid,'PILOT-DENY'),
          ('b6b6027f-2dcf-4d22-a148-3580042c2594'::uuid,'c819ef6c-3d26-4ceb-9a40-5d1c3cb1611f'::uuid,'PILOT-SUP'),
          ('e429d37c-7fa6-4eef-9ef7-4ce7c62b01e8'::uuid,'c95134c9-07b1-4f9b-a263-554b7f95c763'::uuid,'PILOT-FOREIGN')
       ) as expected(org,id,code) on e.organization_id=expected.org
          and e.id=expected.id and e.employee_code=expected.code
          where e.active and e.rank='TEST' and e.removed_date is null)<>4
    then
        raise exception 'replacement staging fixture rejected' using errcode='42501';
    end if;
end $guard$;
"""


def rehearsal_sql(project_ref):
    if project_ref != PROJECT_REF:
        raise ValueError('Replacement staging project only')
    statements = (
        'begin',
        "set local lock_timeout = '5s'",
        "set local statement_timeout = '30s'",
        'lock table public.at_organizations, public.at_employees, public.at_memberships in share mode nowait',
        TARGET_GUARD,
        *candidate_statements(managed_auth=True),
        "select 'PASS: candidate postflight; rollback follows' as rehearsal_result",
        'rollback',
    )
    return ('-- REVIEW ONLY: ' + PROJECT_REF + '.supabase.co\n'
            '-- Entire script in one direct session; no persistence.\n'
            + '\n\n'.join(s.strip().rstrip(';')+';' for s in statements) + '\n')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--staging-project-ref', required=True, choices=[PROJECT_REF])
    parser.add_argument('--confirm-rollback-only', action='store_true', required=True)
    args = parser.parse_args()
    print(rehearsal_sql(args.staging_project_ref), end='')


if __name__ == '__main__':
    main()
