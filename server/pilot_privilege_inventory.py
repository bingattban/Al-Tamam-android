"""Read-only, bounded effective privilege inventory for the direct pilot login.

This is evidence for review, NOT a grant manifest or readiness decision.
Includes effective PUBLIC grants and grant options, even where schema USAGE
is absent. System schemas, extension/system internals, RLS policy semantics,
function bodies/dependencies and type/server/language privileges
are outside this inventory and require separate review. No application rows,
credentials, SQL writes, live activation or network establishment.
"""
from cloud_pilot_plan import PilotConfigRejected, require, screen_pilot_role

MAX_ROWS = 10000
# MAINTAIN exists only on PostgreSQL 17+; the CASE branches below never
# ask the PostgreSQL 16 privilege parser about that privilege.
# All catalog references qualified; no dynamic identifiers or client input.
INVENTORY_SQL = """
with ns as (
    select oid,nspname::text as name from pg_catalog.pg_namespace
    where pg_catalog.left(nspname::text,3) <> 'pg_'
      and nspname <> 'information_schema'
), rel as (
    select c.oid,c.relname::text as name,c.relkind,n.name as schema_name
    from pg_catalog.pg_class c join ns n on n.oid=c.relnamespace
    where c.relkind in ('r','p','v','m','f','S')
), evidence as (
    select 'database'::text as kind,''::text as schema_name,
           pg_catalog.current_database()::text as object_name,''::text as member_name,
           p.priv,pg_catalog.has_database_privilege(current_user,pg_catalog.current_database(),p.priv) as allowed,
           pg_catalog.has_database_privilege(current_user,pg_catalog.current_database(),p.priv||' WITH GRANT OPTION') as grantable
    from (values ('CONNECT'),('CREATE'),('TEMPORARY')) p(priv)
    union all
    select 'schema',n.name,n.name,'',p.priv,
           pg_catalog.has_schema_privilege(current_user,n.oid,p.priv),
           pg_catalog.has_schema_privilege(current_user,n.oid,p.priv||' WITH GRANT OPTION')
    from ns n cross join (values ('USAGE'),('CREATE')) p(priv)
    union all
    select 'relation',r.schema_name,r.name,'',p.priv,
           case when p.priv='MAINTAIN' and pg_catalog.current_setting('server_version_num')::int < 170000
                then false else pg_catalog.has_table_privilege(current_user,r.oid,p.priv) end,
           case when p.priv='MAINTAIN' and pg_catalog.current_setting('server_version_num')::int < 170000
                then false else pg_catalog.has_table_privilege(current_user,r.oid,p.priv||' WITH GRANT OPTION') end
    from rel r cross join (values ('SELECT'),('INSERT'),('UPDATE'),('DELETE'),
        ('TRUNCATE'),('REFERENCES'),('TRIGGER'),('MAINTAIN')) p(priv)
    where r.relkind <> 'S'
    union all
    select 'column',r.schema_name,r.name,a.attname::text,p.priv,
           pg_catalog.has_column_privilege(current_user,r.oid,a.attnum,p.priv),
           pg_catalog.has_column_privilege(current_user,r.oid,a.attnum,p.priv||' WITH GRANT OPTION')
    from rel r join pg_catalog.pg_attribute a on a.attrelid=r.oid
    cross join (values ('SELECT'),('INSERT'),('UPDATE'),('REFERENCES')) p(priv)
    where r.relkind <> 'S' and a.attnum>0 and not a.attisdropped
    union all
    select 'sequence',r.schema_name,r.name,'',p.priv,
           pg_catalog.has_sequence_privilege(current_user,r.oid,p.priv),
           pg_catalog.has_sequence_privilege(current_user,r.oid,p.priv||' WITH GRANT OPTION')
    from rel r cross join (values ('USAGE'),('SELECT'),('UPDATE')) p(priv)
    where r.relkind='S'
    union all
    select 'routine',n.name,f.proname::text,
           pg_catalog.pg_get_function_identity_arguments(f.oid),
           'EXECUTE',pg_catalog.has_function_privilege(current_user,f.oid,'EXECUTE'),
           pg_catalog.has_function_privilege(current_user,f.oid,'EXECUTE WITH GRANT OPTION')
    from pg_catalog.pg_proc f join ns n on n.oid=f.pronamespace
)
select kind,schema_name,object_name,member_name,priv,grantable
from evidence where allowed
order by 1,2,3,4,5
limit 10001
"""

KINDS = {
    'database': frozenset(('CONNECT','CREATE','TEMPORARY')),
    'schema': frozenset(('USAGE','CREATE')),
    'relation': frozenset(('SELECT','INSERT','UPDATE','DELETE','TRUNCATE','REFERENCES','TRIGGER','MAINTAIN')),
    'column': frozenset(('SELECT','INSERT','UPDATE','REFERENCES')),
    'sequence': frozenset(('USAGE','SELECT','UPDATE')),
    'routine': frozenset(('EXECUTE',)),
}


def inventory_pilot_privileges(connection):
    """Use a fresh direct-login connection owned by the caller.

    Start a read-only repeatable-read snapshot, verify the existing role gate,
    collect bounded catalog evidence, always roll back; caller closes.
    A failed rollback is a failed audit. No automatic changes or grant approval.
    """
    try:
        require(connection.autocommit is False and connection.closed is False)
        try:
            with connection.cursor() as cursor:
                cursor.execute('SET TRANSACTION ISOLATION LEVEL REPEATABLE READ, READ ONLY')
                screen_pilot_role(cursor)
                cursor.execute(INVENTORY_SQL)
                rows = cursor.fetchall()
                require(type(rows) is list and len(rows) <= MAX_ROWS)
                seen = set()
                result = []
                for row in rows:
                    require(type(row) is tuple and len(row) == 6)
                    kind,schema,name,member,priv,grantable = row
                    require(all(type(v) is str and len(v) <= 8192 for v in row[:5]))
                    require(kind in KINDS and priv in KINDS[kind] and name and
                            type(grantable) is bool and (bool(schema) == (kind != 'database')))
                    require(row[:5] not in seen)
                    seen.add(row[:5])
                    result.append(row)
                return tuple(result)
        finally:
            connection.rollback()
    except Exception:
        raise PilotConfigRejected('pilot privilege inventory rejected') from None
