"""Read-only independent review of the installed leave policy before gateway use.

For the exact approved synthetic staging selection, with no active test leave.
Run before and after the HTTPS leave scenario. No network or persistent writes.
This verifies database state, not Auth Hook routing or actual token issuance.
"""
import argparse

from cloud_pilot_admin_binding_review import CANDIDATES
from cloud_pilot_admin_leave_install_plan import CANDIDATE, body_guard, definitions
from cloud_pilot_admin_leave_recovery_plan import installed_guard
from cloud_pilot_admin_leave_rehearsal import probe
from cloud_pilot_bound_gateway_rehearsal import PROJECT_REF

METADATA = """
do $metadata$
declare expected record; proc record;
begin
    for expected in select * from (values
        ('at_access.active_membership(uuid)', 'sql', 's', true, 'boolean', 'authenticated'),
        ('at_private.require_active_role(uuid,uuid,uuid)', 'plpgsql', 'v', false, 'text', null),
        ('at_access.block_supervisor_leave_token(jsonb)', 'plpgsql', 's', true, 'jsonb', 'supabase_auth_admin')
    ) as v(signature,language_name,volatility,definer,return_type,allowed_role)
    loop
        select p.*,l.lanname into strict proc
        from pg_catalog.pg_proc p join pg_catalog.pg_language l on l.oid=p.prolang
        where p.oid=expected.signature::regprocedure;
        if proc.proowner<>current_user::regrole::oid
           or proc.lanname<>expected.language_name
           or proc.provolatile::text<>expected.volatility
           or proc.prosecdef<>expected.definer
           or proc.prokind<>'f' or proc.proretset
           or proc.prorettype<>expected.return_type::regtype
           or proc.proconfig is distinct from array['search_path=""']::text[]
           or exists (
               select 1 from pg_catalog.aclexplode(coalesce(proc.proacl,
                      pg_catalog.acldefault('f',proc.proowner))) acl
               where acl.grantee<>proc.proowner
                 and (expected.allowed_role is null
                      or acl.grantee is distinct from expected.allowed_role::regrole::oid
                      or acl.privilege_type<>'EXECUTE' or acl.is_grantable)
           ) then
            raise exception 'installed leave policy metadata mismatch' using errcode='42501';
        end if;
        if expected.allowed_role is not null and
           (not pg_catalog.has_function_privilege(expected.allowed_role,proc.oid,'EXECUTE')
            or pg_catalog.has_function_privilege(expected.allowed_role,proc.oid,'EXECUTE WITH GRANT OPTION')) then
            raise exception 'installed leave policy expected ACL mismatch' using errcode='42501';
        end if;
    end loop;
    if exists(select 1 from at_private.attendance_operation_fences) then
        raise exception 'unexpected pilot fence evidence' using errcode='42501';
    end if;
end $metadata$;
"""
ACTORS = """
do $actors$ begin
    perform set_config('altamam.leave_probe_actors',
        (select jsonb_object_agg(role,user_id)::text from public.at_memberships), true);
end $actors$;
"""


def review_sql(project_ref, admin_user_id, employee_code):
    statements = (
        'begin transaction isolation level repeatable read read only',
        "set local statement_timeout='30s'",
        installed_guard(project_ref, admin_user_id, employee_code),
        body_guard(definitions(CANDIDATE)), METADATA, ACTORS, probe(""),
        "select 'PILOT_INSTALLED_LEAVE_REVIEW_PASS_ONLY' as status, 6 as hook_checks",
        'rollback',
    )
    return ('-- READ ONLY: ' + PROJECT_REF + '.supabase.co\n'
            '-- Verify project and selected account independently. Not activation approval.\n'
            + '\n\n'.join(item.strip().rstrip(';') + ';' for item in statements) + '\n')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--staging-project-ref', required=True, choices=[PROJECT_REF])
    parser.add_argument('--admin-user-id', required=True)
    parser.add_argument('--employee-code', required=True, choices=sorted(CANDIDATES))
    parser.add_argument('--confirm-read-only-review', required=True, action='store_true')
    args = parser.parse_args()
    try:
        print(review_sql(args.staging_project_ref, args.admin_user_id, args.employee_code), end='')
    except ValueError as exc:
        parser.error(str(exc))


if __name__ == '__main__':
    main()
