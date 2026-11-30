-- Read-only baseline gate for a dedicated, not-yet-authorized service login.
-- Run with psql -X -v ON_ERROR_STOP=1 -v candidate_role=ROLE -f this_file
-- against a disposable PostgreSQL database after the final pilot schema.
-- PASS is NOT permission to deploy: no gateway functions or grants exist yet.
\set ON_ERROR_STOP on
begin isolation level repeatable read read only;
set local lock_timeout = '5s';
set local statement_timeout = '30s';
set local search_path = pg_catalog;
with candidate as (
    select oid,rolname,rolcanlogin,rolinherit,rolsuper,rolcreaterole,rolcreatedb,rolreplication,rolbypassrls
    from pg_catalog.pg_roles where rolname::text = :'candidate_role'
), violations as (
    select 'candidate missing' as reason where not exists(select 1 from candidate)
    union all
    select 'final pilot schema missing' where
        pg_catalog.to_regclass('at_private.attendance_edit_tickets') is null or
        pg_catalog.to_regprocedure('at_private.begin_attendance_edit(uuid,jsonb,text,uuid,date)') is null or
        pg_catalog.to_regprocedure('at_private.submit_attendance_edit(uuid,jsonb,text,uuid,uuid,bigint)') is null
    union all
    select 'unsafe role attributes' from candidate r where not r.rolcanlogin or r.rolinherit
        or r.rolsuper or r.rolcreaterole or r.rolcreatedb or r.rolreplication or r.rolbypassrls
        or r.rolname in ('anon','authenticated','service_role','supabase_auth_admin','authenticator','postgres')
    union all
    select 'role membership (incoming or outgoing)' from candidate r where exists (
        select 1 from pg_catalog.pg_auth_members m where m.member=r.oid or m.roleid=r.oid)
    union all
    select 'object ownership' from candidate r where exists (
        select 1 from pg_catalog.pg_shdepend d where d.refclassid='pg_catalog.pg_authid'::regclass
            and d.refobjid=r.oid and d.deptype='o')
    union all
    select 'role startup settings' from candidate r where exists (
        select 1 from pg_catalog.pg_db_role_setting s where s.setrole=r.oid
            and cardinality(s.setconfig)>0)
    union all
    select 'database temporary access' from candidate r where
        pg_catalog.has_database_privilege(r.oid,current_database(),'TEMPORARY')
    union all
    select 'database create or grant option' from candidate r where
        pg_catalog.has_database_privilege(r.oid,current_database(),'CREATE,CONNECT WITH GRANT OPTION,TEMPORARY WITH GRANT OPTION')
    union all
    select 'schema creation: '||n.nspname from candidate r cross join pg_catalog.pg_namespace n
        where pg_catalog.left(n.nspname,3)<>'pg_' and n.nspname<>'information_schema'
        and pg_catalog.has_schema_privilege(r.oid,n.oid,'CREATE,USAGE WITH GRANT OPTION')
    union all
    select 'private schema access: '||n.nspname from candidate r cross join pg_catalog.pg_namespace n
        where n.nspname in ('at_private','at_access','auth')
        and pg_catalog.has_schema_privilege(r.oid,n.oid,'USAGE')
    union all
    select 'table or column access: '||n.nspname||'.'||c.relname
        from candidate r cross join pg_catalog.pg_class c join pg_catalog.pg_namespace n on n.oid=c.relnamespace
        where c.relkind in ('r','p','v','m','f')
        and pg_catalog.left(n.nspname,3)<>'pg_' and n.nspname<>'information_schema'
        and (pg_catalog.has_table_privilege(r.oid,c.oid,'SELECT,INSERT,UPDATE,DELETE,TRUNCATE,REFERENCES,TRIGGER')
            or pg_catalog.has_any_column_privilege(r.oid,c.oid,'SELECT,INSERT,UPDATE,REFERENCES'))
    union all
    select 'sequence access: '||n.nspname||'.'||c.relname
        from candidate r cross join pg_catalog.pg_class c join pg_catalog.pg_namespace n on n.oid=c.relnamespace
        where c.relkind='S'
        and pg_catalog.left(n.nspname,3)<>'pg_' and n.nspname<>'information_schema'
        and pg_catalog.has_sequence_privilege(r.oid,c.oid,'USAGE,SELECT,UPDATE')
    union all
    select 'application function access: '||n.nspname||'.'||p.proname
        from candidate r cross join pg_catalog.pg_proc p join pg_catalog.pg_namespace n on n.oid=p.pronamespace
        where pg_catalog.left(n.nspname,3)<>'pg_' and n.nspname<>'information_schema'
        and (n.nspname in ('at_private','at_access') or
            (n.nspname='public' and pg_catalog.left(p.proname,3)='at_') or
            pg_catalog.has_schema_privilege(r.oid,n.oid,'USAGE'))
        and pg_catalog.has_function_privilege(r.oid,p.oid,'EXECUTE')
)
select count(*)=0 as preflight_ok,
       coalesce(string_agg(reason,'; ' order by reason),'none') as preflight_violations
from violations \gset
\if :preflight_ok
    \echo 'PASS: isolated role baseline only; gateway not authorized'
\else
    \echo 'Rejected baseline:' :preflight_violations
    do $$ begin raise exception 'service role preflight rejected' using errcode='42501'; end $$;
\endif
rollback;
