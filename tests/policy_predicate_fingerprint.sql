-- Read-only canonical policy snapshot. Compare only on the same PostgreSQL version
-- against a trusted clean installation, never learn a baseline from a suspect database.
\set ON_ERROR_STOP on
begin transaction isolation level repeatable read read only;
set local search_path = pg_catalog;
set local statement_timeout = '120s';
set local lock_timeout = '5s';
select count(*)::text || '|' || coalesce(md5(jsonb_agg(jsonb_build_array(
    n.nspname,c.relname,p.polname,pg_get_expr(p.polqual,p.polrelid,false),
    pg_get_expr(p.polwithcheck,p.polrelid,false)) order by
    n.nspname::text collate "C",c.relname::text collate "C",p.polname::text collate "C")::text),'missing')
from pg_policy p join pg_class c on c.oid=p.polrelid
join pg_namespace n on n.oid=c.relnamespace
where n.nspname in ('at_private','at_access') or (n.nspname='public' and left(c.relname,3)='at_');
rollback;
