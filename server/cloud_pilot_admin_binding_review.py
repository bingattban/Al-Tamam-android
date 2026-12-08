"""Generate an explicit admin binding selection review, staging only.

Read-only SQL, no network, no default account or employee, no activation.
"""
import argparse
from uuid import UUID

from cloud_pilot_bound_gateway_rehearsal import PROJECT_REF, bound_guard

ORG = "b6b6027f-2dcf-4d22-a148-3580042c2594"
CANDIDATES = {
    "PILOT-ALLOW": "1d716dd8-65d1-4f1d-a1a3-c0d2e5fc1d19",
    "PILOT-DENY": "3f8203fc-d892-4898-88a9-d4cb829323fc",
}


def selection_guard(project_ref, admin_user_id, employee_code):
    if project_ref != PROJECT_REF:
        raise ValueError("Replacement staging project only")
    if employee_code not in CANDIDATES:
        raise ValueError("Select an explicit eligible synthetic employee")
    actor = str(UUID(admin_user_id))
    employee = CANDIDATES[employee_code]
    return f"""
do $selection$ begin
    if (select count(*) from public.at_memberships
        where organization_id='{ORG}' and role='admin' and active
          and user_id='{actor}' and linked_employee_id is null) <> 1
       or (select count(*) from public.at_employees
        where organization_id='{ORG}' and id='{employee}'
          and employee_code='{employee_code}' and active and removed_date is null) <> 1
       or exists(select 1 from public.at_memberships
        where organization_id='{ORG}' and linked_employee_id='{employee}') then
        raise exception 'explicit pilot admin selection mismatch' using errcode='42501';
    end if;
end $selection$;
"""


def review_sql(project_ref, admin_user_id, employee_code):
    selection = selection_guard(project_ref, admin_user_id, employee_code)
    return f"""-- REVIEW ONLY: {PROJECT_REF}.supabase.co
-- Independently verify the project and operator-approved account and employee.
-- No binding, session changes, Auth configuration or policy installation.
begin transaction isolation level repeatable read read only;
set local statement_timeout='30s';
{bound_guard()}
{selection}
select 'PILOT_ADMIN_SELECTION_REVIEW_ONLY' as status, '{employee_code}' as employee_code;
rollback;
"""


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--staging-project-ref", required=True, choices=[PROJECT_REF])
    parser.add_argument("--admin-user-id", required=True)
    parser.add_argument("--employee-code", required=True, choices=sorted(CANDIDATES))
    parser.add_argument("--confirm-read-only-review", required=True, action="store_true")
    args = parser.parse_args()
    try:
        print(review_sql(args.staging_project_ref, args.admin_user_id, args.employee_code), end="")
    except ValueError as exc:
        parser.error(str(exc))


if __name__ == "__main__":
    main()
