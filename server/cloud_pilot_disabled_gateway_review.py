"""Read-only review of the installed, still-disabled staging gateway.

No connection, secrets, installation or activation. The operator must verify
the project identity independently. Does not authorize runtime deployment.
"""
import argparse

from cloud_pilot_disabled_gateway_install_plan import DISABLED_POSTFLIGHT, PROJECT_REF
from cloud_pilot_bound_gateway_rehearsal import POSTFLIGHT
from pilot_execution_candidate import (
    LOCK_TABLES, FENCE_TABLE, MANAGED_AUTH_POSTFLIGHT, NORMAL, OVERRIDE, SESSION_LOCK,
)

# Fixed reviewed object names; never accept SQL identifiers from the CLI.
POLICY_CHECK = """
do $policy_review$
declare target text; policy record; expected_count integer:=0;
begin
    foreach target in array array[__LOCK_TABLES__] loop
        if not exists(select 1 from pg_catalog.pg_class where oid=target::regclass and relrowsecurity) then
            raise exception 'gateway lock table RLS disabled';
        end if;
        for policy in select * from pg_catalog.pg_policies
             where schemaname=split_part(target,'.',1) and tablename=split_part(target,'.',2)
               and policyname in ('pilot_executor_select','pilot_executor_lock','pilot_executor_no_update')
        loop
            if policy.roles is distinct from array['altamam_fence_executor'::name]
               or policy.qual is distinct from 'true'
               or (policy.policyname='pilot_executor_select' and
                   (policy.cmd<>'SELECT' or policy.permissive<>'PERMISSIVE' or policy.with_check is not null))
               or (policy.policyname='pilot_executor_lock' and
                   (policy.cmd<>'UPDATE' or policy.permissive<>'PERMISSIVE' or policy.with_check is distinct from 'false'))
               or (policy.policyname='pilot_executor_no_update' and
                   (policy.cmd<>'UPDATE' or policy.permissive<>'RESTRICTIVE' or policy.with_check is distinct from 'false')) then
                raise exception 'gateway lock policy differs';
            end if;
            expected_count:=expected_count+1;
        end loop;
    end loop;
    if expected_count<>__LOCK_COUNT__ then raise exception 'gateway lock policy inventory differs'; end if;
    if not exists(select 1 from pg_catalog.pg_class where oid='__FENCE__'::regclass and relrowsecurity)
       or (select count(*) from pg_catalog.pg_policies where schemaname='at_private'
           and tablename='attendance_operation_fences' and roles=array['altamam_fence_executor'::name]
           and permissive='PERMISSIVE'
           and ((policyname='pilot_executor_select' and cmd='SELECT' and qual='true' and with_check is null)
             or (policyname='pilot_executor_insert' and cmd='INSERT' and qual is null and with_check='true')))<>2
       or (select count(*) from pg_catalog.pg_policies where (schemaname='public' and left(tablename,3)='at_')
           or schemaname='at_private')<>__TOTAL__ then
        raise exception 'gateway fence or policy inventory differs';
    end if;
end $policy_review$
""".replace('__LOCK_TABLES__', ','.join("'" + name + "'" for name in LOCK_TABLES)).replace(
    '__LOCK_COUNT__', str(3 * len(LOCK_TABLES))).replace('__FENCE__', FENCE_TABLE).replace(
    '__TOTAL__', str(34 + 3 * len(LOCK_TABLES) + 2))

BOUNDARY_CHECK = """
do $boundary$
declare target record; client text; fn text;
begin
    if session_user<>current_user
       or not exists(select 1 from pg_catalog.pg_proc p
           where p.oid='__SESSION__'::regprocedure and p.prosecdef
             and p.proowner=current_user::regrole::oid
             and p.proconfig=array['search_path=""']::text[])
       or (select count(*) from pg_catalog.pg_proc p join pg_catalog.pg_namespace n on n.oid=p.pronamespace
           where n.nspname='at_pilot_exec')<>2 then
        raise exception 'gateway helper or wrapper inventory differs';
    end if;
    foreach client in array array['anon','authenticated','service_role','supabase_auth_admin'] loop
        if pg_catalog.has_schema_privilege(client,'at_pilot_exec','USAGE,CREATE')
           or pg_catalog.pg_has_role(client,'altamam_fence_gateway','MEMBER')
           or pg_catalog.pg_has_role(client,'altamam_fence_executor','MEMBER') then
            raise exception 'client can access gateway';
        end if;
        foreach fn in array array['__NORMAL__','__OVERRIDE__'] loop
            if pg_catalog.has_function_privilege(client,fn,'EXECUTE') then
                raise exception 'client can execute gateway wrapper';
            end if;
        end loop;
    end loop;
    for target in select c.oid from pg_catalog.pg_class c join pg_catalog.pg_namespace n on n.oid=c.relnamespace
         where c.relkind in ('r','p','v','m','f') and
             (n.nspname='at_private' or (n.nspname='public' and left(c.relname,3)='at_'))
    loop
        if pg_catalog.has_table_privilege('altamam_fence_gateway',target.oid,'SELECT,INSERT,UPDATE,DELETE,TRUNCATE,REFERENCES,TRIGGER')
           or pg_catalog.has_any_column_privilege('altamam_fence_gateway',target.oid,'SELECT,INSERT,UPDATE,REFERENCES') then
            raise exception 'gateway has direct application data privilege';
        end if;
    end loop;
    if exists(select 1 from pg_catalog.pg_stat_activity where usename in ('altamam_fence_gateway','altamam_fence_executor')) then
        raise exception 'unexpected active gateway session';
    end if;
end $boundary$
""".replace('__SESSION__', SESSION_LOCK).replace('__NORMAL__', NORMAL).replace('__OVERRIDE__', OVERRIDE)


def review_statements():
    return (POSTFLIGHT, DISABLED_POSTFLIGHT, MANAGED_AUTH_POSTFLIGHT, POLICY_CHECK, BOUNDARY_CHECK)


def review_sql(project_ref):
    if project_ref != PROJECT_REF:
        raise ValueError('Replacement staging project only')
    statements = ('begin transaction isolation level repeatable read read only',
                  "set local statement_timeout='30s'", *review_statements(),
                  "select 'DISABLED_GATEWAY_REVIEW_PASS_ONLY' as status",
                  'rollback')
    return ('-- READ ONLY; verify the approved staging project independently.\n'
            + '\n\n'.join(s.strip().rstrip(';')+';' for s in statements) + '\n')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--staging-project-ref', required=True, choices=[PROJECT_REF])
    parser.add_argument('--confirm-read-only-review', action='store_true', required=True)
    args = parser.parse_args()
    print(review_sql(args.staging_project_ref), end='')


if __name__ == '__main__':
    main()
