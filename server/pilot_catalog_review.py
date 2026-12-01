"""Read-only fingerprint of reviewed RLS and routine definitions.

Separate from privilege inventory. Exact fingerprints detect catalog drift,
not semantic correctness, safe dependencies, or live authorization. Scope is
explicit and independently reviewed; no application data or grants are changed.
"""
import hashlib
import json
import re
from dataclasses import dataclass

from cloud_pilot_plan import PilotConfigRejected, require, screen_pilot_role

MAX_OBJECTS = 10000
MAX_BYTES = 16 * 1024 * 1024
PROJECT_SCHEMAS = ('at_private', 'auth', 'public')
EVIDENCE_SQL = """
with ns as (
    select oid,nspname::text as name from pg_catalog.pg_namespace
    where nspname::text = any(%s::text[])
), rel as (
    select c.*,n.name as schema_name from pg_catalog.pg_class c
    join ns n on n.oid=c.relnamespace where c.relkind in ('r','p')
), evidence as (
    select 'schema'::text as kind,n.name as schema_name,n.name as object_name,
           ''::text as identity,
           pg_catalog.jsonb_build_object('owner',pg_catalog.pg_get_userbyid(s.nspowner)) as definition
    from ns n join pg_catalog.pg_namespace s on s.oid=n.oid
    union all
    select 'table',r.schema_name,r.relname::text,'',
           pg_catalog.jsonb_build_object('owner',pg_catalog.pg_get_userbyid(r.relowner),
               'kind',r.relkind::text,'rls',r.relrowsecurity,'force',r.relforcerowsecurity)
    from rel r
    union all
    select 'policy',r.schema_name,r.relname::text,p.polname::text,
           pg_catalog.jsonb_build_object(
               'command',p.polcmd::text,'permissive',p.polpermissive,
               'roles',array(select case when x=0 then 'PUBLIC' else pg_catalog.pg_get_userbyid(x)::text end
                             from pg_catalog.unnest(p.polroles) x order by 1),
               'using',pg_catalog.pg_get_expr(p.polqual,p.polrelid,false),
               'check',pg_catalog.pg_get_expr(p.polwithcheck,p.polrelid,false))
    from rel r join pg_catalog.pg_policy p on p.polrelid=r.oid
    union all
    select 'routine',n.name,f.proname::text,
           pg_catalog.pg_get_function_identity_arguments(f.oid),
           pg_catalog.jsonb_build_object('owner',pg_catalog.pg_get_userbyid(f.proowner),
               'kind',f.prokind::text,'definer',f.prosecdef,'leakproof',f.proleakproof,
               'config',f.proconfig,'definition',pg_catalog.pg_get_functiondef(f.oid))
    from pg_catalog.pg_proc f join ns n on n.oid=f.pronamespace
    where f.prokind in ('f','p','w')
)
select kind,schema_name,object_name,identity,definition::text
from evidence order by 1,2,3,4 limit 10001
"""


@dataclass(frozen=True)
class CatalogEvidence:
    schemas: tuple
    entries: tuple
    sha256: str


def scope(schemas):
    require(type(schemas) is tuple and 0 < len(schemas) <= 16)
    require(all(type(s) is str and re.fullmatch(r'[a-z][a-z0-9_]{0,62}',s)
                and not s.startswith('pg_') and s!='information_schema' for s in schemas))
    require(len(set(schemas))==len(schemas))
    return tuple(sorted(schemas))


def canonical(value):
    return json.dumps(value,sort_keys=True,ensure_ascii=True,separators=(',',':'),
                      allow_nan=False).encode('ascii')


def fingerprint(rows, *, schemas=PROJECT_SCHEMAS):
    """Return object identities and definition digests, not routine bodies."""
    try:
        schemas=scope(schemas)
        require(type(rows) is list and len(rows)<=MAX_OBJECTS)
        entries=[]
        seen=set()
        found=set()
        total=0
        for row in rows:
            require(type(row) is tuple and len(row)==5)
            kind,schema,name,identity,definition=row
            require(all(type(v) is str and '\x00' not in v for v in row))
            require(kind in ('schema','table','policy','routine') and schema in schemas
                    and name and all(len(v)<=8192 for v in row[:4]))
            require(row[:4] not in seen)
            seen.add(row[:4])
            if kind=='schema':
                require(name==schema and identity=='')
                found.add(schema)
            elif kind=='table':
                require(identity=='')
            elif kind=='policy':
                require(bool(identity))
            total+=len(definition.encode('utf-8'))
            require(total<=MAX_BYTES)
            payload=json.loads(definition)
            require(type(payload) is dict)
            entries.append(row[:4]+(hashlib.sha256(canonical(payload)).hexdigest(),))
        require(found==set(schemas))
        entries=tuple(sorted(entries))
        digest=hashlib.sha256(canonical({'version':1,'schemas':schemas,'entries':entries})).hexdigest()
        return CatalogEvidence(schemas,entries,digest)
    except Exception:
        raise PilotConfigRejected('pilot catalog evidence rejected') from None


def inventory_catalog(connection, *, schemas=PROJECT_SCHEMAS):
    """Fresh direct-login read-only snapshot, always rollback, caller closes."""
    try:
        schemas=scope(schemas)
        require(connection.autocommit is False and connection.closed is False)
        try:
            with connection.cursor() as cursor:
                cursor.execute('SET TRANSACTION ISOLATION LEVEL REPEATABLE READ, READ ONLY')
                cursor.execute('SET LOCAL search_path = pg_catalog')
                screen_pilot_role(cursor)
                cursor.execute(EVIDENCE_SQL,(list(schemas),))
                return fingerprint(cursor.fetchall(),schemas=schemas)
        finally:
            connection.rollback()
    except Exception:
        raise PilotConfigRejected('pilot catalog inventory rejected') from None


def verify_reviewed_catalog(connection, *, approved_sha256, schemas=PROJECT_SCHEMAS):
    """Compare with an independently reviewed fingerprint, never self-approve."""
    try:
        require(type(approved_sha256) is str and re.fullmatch(r'[0-9a-f]{64}',approved_sha256))
        evidence=inventory_catalog(connection,schemas=schemas)
        require(evidence.sha256==approved_sha256)
        return evidence
    except Exception:
        raise PilotConfigRejected('pilot catalog review rejected') from None
