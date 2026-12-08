"""Generate a guarded, rollback-only leave policy rehearsal for replacement staging.

No network access, credentials, Auth configuration, permanent binding or install.
PILOT-DENY is only a temporary synthetic beneficiary, not the owner's account link.
"""
import argparse
from pathlib import Path
from uuid import UUID

from cloud_pilot_admin_binding_review import CANDIDATES, selection_guard

from cloud_pilot_bound_gateway_rehearsal import bound_guard, PROJECT_REF

CANDIDATE = Path(__file__).resolve().with_name("admin_leave_gate_candidate.sql")
ORG = "b6b6027f-2dcf-4d22-a148-3580042c2594"
ADMIN_EMPLOYEE = "3f8203fc-d892-4898-88a9-d4cb829323fc"
SUP_EMPLOYEE = "c819ef6c-3d26-4ceb-9a40-5d1c3cb1611f"
GRANT = "ab000000-0000-4000-8000-000000000001"


def probe(blocked):
    if blocked not in ("", "admin", "supervisor", "admin,supervisor"):
        raise ValueError("Unexpected blocked role set")
    return f"""
set local role supabase_auth_admin;
do $probe$ declare actor record; method text; claims jsonb; response jsonb; checks integer:=0;
begin
    for actor in select * from jsonb_each_text(current_setting('altamam.leave_probe_actors')::jsonb) loop
        foreach method in array array['password','token_refresh'] loop
            claims:=jsonb_build_object('role','authenticated','sub',actor.value,'probe','synthetic');
            response:=at_access.block_supervisor_leave_token(jsonb_build_object(
                'user_id',actor.value,'claims',claims,'authentication_method',method));
            if actor.key=any(string_to_array('{blocked}',',')) then
                if (response->'error'->>'http_code') is distinct from '403' or response ? 'claims' then
                    raise exception 'blocked role received claims: %',actor.key;
                end if;
            elsif response is distinct from jsonb_build_object('claims',claims) then
                raise exception 'eligible role denied or claims changed: %',actor.key;
            end if;
            checks:=checks+1;
        end loop;
    end loop;
    if checks<>6 then raise exception 'incomplete hook probe'; end if;
end $probe$;
reset role;
"""


def leave_case(name, kind, offset, frozen, beneficiaries, blocked):
    # All inputs are fixed synthetic cases below, never operator-supplied SQL.
    members = ",\n".join(f"('{ORG}','{GRANT}','{employee}')" for employee in beneficiaries)
    return f"""
savepoint {name};
insert into public.at_leave_permission_grants(organization_id,id,grant_type,scope_type,start_date,end_date)
 values('{ORG}','{GRANT}','{kind}','individual',
 (statement_timestamp() at time zone 'Asia/Aden')::date+({offset}),
 (statement_timestamp() at time zone 'Asia/Aden')::date+({offset}));
insert into public.at_leave_permission_members values {members};
""" + (f"update public.at_leave_permission_grants set is_frozen=true where organization_id='{ORG}' and id='{GRANT}';\n" if frozen else "") + probe(blocked) + f"rollback to savepoint {name};\nrelease savepoint {name};\n"


def rehearsal_sql(project_ref):
    """Preserve the fixed synthetic fixture rehearsal; not an approved selection."""
    return _rehearsal_sql(project_ref, ADMIN_EMPLOYEE, "", "")


def selected_rehearsal_sql(project_ref, admin_user_id, employee_code):
    selection = selection_guard(project_ref, admin_user_id, employee_code)
    actor = str(UUID(admin_user_id))
    return _rehearsal_sql(project_ref, CANDIDATES[employee_code], selection,
                          f"and user_id='{actor}'")


def _rehearsal_sql(project_ref, admin_employee, selection, actor_predicate):
    if project_ref != PROJECT_REF:
        raise ValueError("Replacement staging project only")
    candidate = CANDIDATE.read_text(encoding="utf-8")
    # Use the reviewed candidate verbatim, within a single mandatory rollback.
    return f"""-- REVIEW ONLY: {PROJECT_REF}.supabase.co
-- Independently verify project; execute the entire batch in one direct session.
-- Never commit. No Auth users, sessions or configuration are changed.
begin;
set transaction isolation level serializable;
set local lock_timeout='5s';
set local statement_timeout='30s';
lock table public.at_organizations, public.at_shifts, public.at_employees,
    public.at_memberships, public.at_supervisor_scope, public.at_attendance,
    public.at_leave_permission_grants, public.at_leave_permission_members in share row exclusive mode;
{bound_guard()}
{selection}
savepoint candidate_review;
{candidate}
do $actors$ begin
    perform set_config('altamam.leave_probe_actors',
        (select jsonb_object_agg(role,user_id)::text from public.at_memberships), true);
end $actors$;
""" + probe("admin") + f"""
do $bind$ begin
    update public.at_memberships set linked_employee_id='{admin_employee}'
    where organization_id='{ORG}' and role='admin' and active and linked_employee_id is null {actor_predicate};
    if not found then raise exception 'temporary admin link missing'; end if;
end $bind$;
""" + probe("") + "".join((
        leave_case("draft_case", "leave", 0, False, (admin_employee, SUP_EMPLOYEE), ""),
        leave_case("permission_case", "permission", 0, True, (admin_employee, SUP_EMPLOYEE), ""),
        leave_case("future_case", "leave", 1, True, (admin_employee, SUP_EMPLOYEE), ""),
        leave_case("past_case", "leave", -1, True, (admin_employee, SUP_EMPLOYEE), ""),
        leave_case("admin_case", "leave", 0, True, (admin_employee,), "admin"),
        leave_case("supervisor_case", "leave", 0, True, (SUP_EMPLOYEE,), "supervisor"),
        leave_case("both_case", "leave", 0, True, (admin_employee, SUP_EMPLOYEE), "admin,supervisor"),
    )) + probe("") + f"""
rollback to savepoint candidate_review;
release savepoint candidate_review;
{bound_guard()}
{selection}
select 'PILOT_ADMIN_LEAVE_REHEARSAL_PASS_ROLLBACK_ONLY' as status, 60 as checks;
rollback;
"""


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--staging-project-ref", required=True, choices=[PROJECT_REF])
    parser.add_argument("--confirm-rollback-only", required=True, action="store_true")
    parser.add_argument("--admin-user-id")
    parser.add_argument("--employee-code", choices=sorted(CANDIDATES))
    args = parser.parse_args()
    if (args.admin_user_id is None) != (args.employee_code is None):
        parser.error("Both explicit selection arguments are required together")
    try:
        source = (rehearsal_sql(args.staging_project_ref) if args.admin_user_id is None
                  else selected_rehearsal_sql(args.staging_project_ref, args.admin_user_id,
                                              args.employee_code))
    except ValueError as exc:
        parser.error(str(exc))
    print(source, end="")


if __name__ == "__main__":
    main()
