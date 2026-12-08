"""Offline, staging-only recovery candidate for the expanded leave policy.

Would persist recovery if separately approved and executed. Never connects.
Not a production rollback; stop pilot access before a hosted recovery.
"""
import argparse
from uuid import UUID

from cloud_pilot_admin_binding_review import CANDIDATES, ORG, selection_guard
from cloud_pilot_admin_leave_install_plan import (
    BASELINE, CANDIDATE, FUNCTIONS, FUNCTION_OIDS, definitions, body_guard,
)
from cloud_pilot_admin_leave_rehearsal import probe
from cloud_pilot_bound_gateway_rehearsal import PROJECT_REF, bound_guard


def installed_guard(project_ref, admin_user_id, employee_code):
    # Validate the same explicit selection, with no default or free-form SQL.
    selection_guard(project_ref, admin_user_id, employee_code)
    actor = str(UUID(admin_user_id))
    employee = CANDIDATES[employee_code]
    guard = bound_guard()
    original = "m.role in ('super_admin','admin') and m.linked_employee_id is null"
    replacement = (
        "(m.role='super_admin' and m.linked_employee_id is null) or "
        f"(m.role='admin' and m.user_id='{actor}' and m.linked_employee_id='{employee}')"
    )
    if guard.count(original) != 1:
        raise ValueError("Reviewed membership guard changed")
    return guard.replace(original, replacement) + f"""
do $installed_selection$ begin
    if (select count(*) from public.at_memberships
        where organization_id='{ORG}' and user_id='{actor}' and role='admin'
          and active and linked_employee_id='{employee}')<>1
       or (select count(*) from public.at_memberships where linked_employee_id='{employee}')<>1
       or not exists(select 1 from public.at_employees
          where organization_id='{ORG}' and id='{employee}' and employee_code='{employee_code}'
            and active and removed_date is null) then
        raise exception 'installed selection mismatch' using errcode='42501';
    end if;
end $installed_selection$;
"""


def recovery_plan(project_ref, admin_user_id, employee_code):
    preflight = installed_guard(project_ref, admin_user_id, employee_code)
    actor = str(UUID(admin_user_id))
    employee = CANDIDATES[employee_code]
    baseline, candidate = definitions(BASELINE), definitions(CANDIDATE)
    statements = "\n\n".join(baseline[name][0].replace(
        "create function", "create or replace function", 1) for name in FUNCTIONS)
    return f"""-- REVIEW ONLY; NOT APPROVED FOR EXECUTION: {PROJECT_REF}.supabase.co
-- Stop pilot access and independently verify project, selection and recovery approval.
-- Restores the previous supervisor-only policy. Never use on production.
begin;
set transaction isolation level serializable;
set local lock_timeout='5s';
set local statement_timeout='30s';
lock table public.at_organizations, public.at_shifts, public.at_employees,
    public.at_memberships, public.at_supervisor_scope, public.at_attendance,
    public.at_leave_permission_grants, public.at_leave_permission_members in share row exclusive mode;
{preflight}
{body_guard(candidate)}
do $snapshot$ begin
    perform set_config('altamam.leave_recovery_metadata',
        (select jsonb_agg(to_jsonb(p)-'prosrc' order by p.oid)::text
         from pg_catalog.pg_proc p where p.oid in ({FUNCTION_OIDS})), true);
    perform set_config('altamam.leave_recovery_memberships',
        (select jsonb_agg(to_jsonb(m)-'linked_employee_id' order by m.user_id)::text
         from public.at_memberships m), true);
    perform set_config('altamam.leave_probe_actors',
        (select jsonb_object_agg(role,user_id)::text from public.at_memberships), true);
end $snapshot$;
{statements}
do $unbind$ declare affected integer; begin
    update public.at_memberships set linked_employee_id=null
    where organization_id='{ORG}' and user_id='{actor}' and role='admin'
      and active and linked_employee_id='{employee}';
    get diagnostics affected = row_count;
    if affected<>1 then raise exception 'admin recovery cardinality mismatch'; end if;
end $unbind$;
{body_guard(baseline)}
{bound_guard()}
{selection_guard(project_ref, admin_user_id, employee_code)}
do $postflight$ begin
    if (select jsonb_agg(to_jsonb(p)-'prosrc' order by p.oid)
        from pg_catalog.pg_proc p where p.oid in ({FUNCTION_OIDS}))
           is distinct from current_setting('altamam.leave_recovery_metadata')::jsonb
       or (select jsonb_agg(to_jsonb(m)-'linked_employee_id' order by m.user_id)
           from public.at_memberships m)
           is distinct from current_setting('altamam.leave_recovery_memberships')::jsonb then
        raise exception 'leave recovery metadata mismatch' using errcode='42501';
    end if;
end $postflight$;
{probe("")}
select 'PILOT_ADMIN_LEAVE_RECOVERY_PLAN_PASS' as status;
commit;
"""


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--staging-project-ref", required=True, choices=[PROJECT_REF])
    parser.add_argument("--admin-user-id", required=True)
    parser.add_argument("--employee-code", required=True, choices=sorted(CANDIDATES))
    parser.add_argument("--confirm-recovery-plan-review", required=True, action="store_true")
    args = parser.parse_args()
    try:
        print(recovery_plan(args.staging_project_ref, args.admin_user_id, args.employee_code), end="")
    except ValueError as exc:
        parser.error(str(exc))


if __name__ == "__main__":
    main()
