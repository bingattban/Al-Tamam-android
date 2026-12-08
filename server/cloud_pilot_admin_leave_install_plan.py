"""Offline candidate for atomic staging admin binding and leave-policy install.

Generated SQL can persist changes if separately approved and executed.
No network, default selection, Auth configuration or production execution.
"""
import argparse
from pathlib import Path
import re
from uuid import UUID

from cloud_pilot_admin_binding_review import CANDIDATES, ORG, selection_guard
from cloud_pilot_admin_leave_rehearsal import CANDIDATE, probe
from cloud_pilot_bound_gateway_rehearsal import PROJECT_REF, bound_guard

BASELINE = Path(__file__).resolve().with_name("schema_access_gate.sql")
FUNCTIONS = {
    "at_access.active_membership": "uuid",
    "at_private.require_active_role": "uuid,uuid,uuid",
    "at_access.block_supervisor_leave_token": "jsonb",
}
FUNCTION_OIDS = ", ".join(f"'{name}({args})'::regprocedure" for name, args in FUNCTIONS.items())


def definitions(path):
    source = path.read_text(encoding="utf-8")
    result = {}
    for name in FUNCTIONS:
        pattern = (r"(?ms)^create (?:or replace )?function " + re.escape(name)
                   + r"\([^\n]*\n.*? as \$\$(.*?)\$\$;")
        matches = list(re.finditer(pattern, source))
        if len(matches) != 1:
            raise ValueError("Unexpected reviewed function structure: " + name)
        result[name] = (matches[0].group(0), matches[0].group(1))
    return result


def body_guard(defs):
    predicates = []
    for name, args in FUNCTIONS.items():
        body = defs[name][1]
        if "$reviewed_body$" in body:
            raise ValueError("Unexpected body delimiter")
        predicates.append(f"(select prosrc from pg_catalog.pg_proc where oid='{name}({args})'::regprocedure) "
                          f"is distinct from $reviewed_body${body}$reviewed_body$")
    return ("do $bodies$ begin\n    if " + "\n       or ".join(predicates)
            + "\n    then raise exception 'leave policy function body mismatch' using errcode='42501';\n"
              "    end if;\nend $bodies$;\n")


def install_plan(project_ref, admin_user_id, employee_code):
    selection = selection_guard(project_ref, admin_user_id, employee_code)
    actor = str(UUID(admin_user_id))
    employee = CANDIDATES[employee_code]
    baseline, candidate = definitions(BASELINE), definitions(CANDIDATE)
    # Only the three reviewed CREATE OR REPLACE statements are emitted.
    statements = "\n\n".join(candidate[name][0] for name in FUNCTIONS)
    return f"""-- REVIEW ONLY; NOT APPROVED FOR EXECUTION: {PROJECT_REF}.supabase.co
-- Independent project, owner selection, rollback rehearsal and recovery review required.
-- This candidate would persist a binding and three policy bodies if executed and committed.
begin;
set transaction isolation level serializable;
set local lock_timeout='5s';
set local statement_timeout='30s';
lock table public.at_organizations, public.at_shifts, public.at_employees,
    public.at_memberships, public.at_supervisor_scope, public.at_attendance,
    public.at_leave_permission_grants, public.at_leave_permission_members in share row exclusive mode;
{bound_guard()}
{selection}
{body_guard(baseline)}
do $snapshot$ begin
    perform set_config('altamam.leave_install_metadata',
        (select jsonb_agg(to_jsonb(p)-'prosrc' order by p.oid)::text
         from pg_catalog.pg_proc p where p.oid in ({FUNCTION_OIDS})), true);
    perform set_config('altamam.leave_install_memberships',
        (select jsonb_agg(to_jsonb(m)-'linked_employee_id' order by m.user_id)::text
         from public.at_memberships m), true);
    perform set_config('altamam.leave_probe_actors',
        (select jsonb_object_agg(role,user_id)::text from public.at_memberships), true);
end $snapshot$;
do $bind$ declare affected integer; begin
    update public.at_memberships set linked_employee_id='{employee}'
    where organization_id='{ORG}' and user_id='{actor}' and role='admin'
      and active and linked_employee_id is null;
    get diagnostics affected = row_count;
    if affected<>1 then raise exception 'admin binding cardinality mismatch'; end if;
end $bind$;
{statements}
{body_guard(candidate)}
do $postflight$ begin
    if (select jsonb_agg(to_jsonb(p)-'prosrc' order by p.oid)
        from pg_catalog.pg_proc p where p.oid in ({FUNCTION_OIDS}))
           is distinct from current_setting('altamam.leave_install_metadata')::jsonb
       or (select jsonb_agg(to_jsonb(m)-'linked_employee_id' order by m.user_id)
           from public.at_memberships m)
           is distinct from current_setting('altamam.leave_install_memberships')::jsonb
       or (select count(*) from public.at_memberships where organization_id='{ORG}'
           and user_id='{actor}' and role='admin' and linked_employee_id='{employee}')<>1
       or (select count(*) from public.at_memberships where linked_employee_id='{employee}')<>1
       or (select count(*) from public.at_memberships where role='super_admin' and linked_employee_id is null)<>1
       or (select count(*) from public.at_memberships where role='supervisor'
           and linked_employee_id='c819ef6c-3d26-4ceb-9a40-5d1c3cb1611f')<>1
       or exists(select 1 from public.at_leave_permission_grants)
       or exists(select 1 from public.at_leave_permission_members)
       or exists(select 1 from public.at_attendance) then
        raise exception 'leave policy install postflight mismatch' using errcode='42501';
    end if;
end $postflight$;
{probe("")}
select 'PILOT_ADMIN_LEAVE_INSTALL_PLAN_PASS' as status;
commit;
"""


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--staging-project-ref", required=True, choices=[PROJECT_REF])
    parser.add_argument("--admin-user-id", required=True)
    parser.add_argument("--employee-code", required=True, choices=sorted(CANDIDATES))
    parser.add_argument("--confirm-install-plan-review", required=True, action="store_true")
    args = parser.parse_args()
    try:
        print(install_plan(args.staging_project_ref, args.admin_user_id, args.employee_code), end="")
    except ValueError as exc:
        parser.error(str(exc))


if __name__ == "__main__":
    main()
