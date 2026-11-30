"""Phase 129: host-only PostgreSQL rehearsal. No commit or production path.
Use ONLY synthetic snapshots in a disposable local DB. Phase 127/128 remain open.
"""
import hashlib, hmac, json, os, re, stat, time
from pathlib import Path
from migration_destination_contract import COLUMNS, PRIMARY_KEYS, NULLABLE_COLUMNS, PROJECTED_FOREIGN_KEYS, UNIQUE_KEYS
from migration_destination_read import DestinationRejected, require, normalize, row_tuple, read_table, reconcile
from uuid import UUID

ORDER=('at_shifts','at_statuses','at_employee_code_registry','at_employees','at_memberships','at_supervisor_scope',
       'at_employee_membership_periods','at_employee_history','at_status_history',
       'at_months','at_leave_permission_grants','at_leave_permission_members','at_grant_member_periods',
       'at_attendance','at_excluded_attendance','at_reminder_notes') + tuple(t for t in COLUMNS if t.startswith('at_imported_'))
assert set(ORDER)==set(COLUMNS) and len(ORDER)==30

# Operational rows outside the import projection must not be reused as if the
# target were new. Fixed reviewed inventory: never accept identifiers from a plan.
UNPROJECTED_ORG_TABLES=(
    'public.at_audit_logs','public.at_reminder_reads',
    'at_private.pending_resolution_receipts','at_private.grant_receipts',
    'at_private.grant_receipt_members','at_private.correction_receipts',
    'at_private.attendance_receipts','at_private.attendance_operation_fences',
    'at_private.rollover_provenance','at_private.attendance_edit_roles',
    'at_private.attendance_edit_tickets',
)
LOCKED_TABLES=tuple(sorted({'public.'+t for t in COLUMNS}|{'public.at_organizations'}|set(UNPROJECTED_ORG_TABLES)))


def require_no_operational_rows(cursor, org):
    for table in UNPROJECTED_ORG_TABLES:
        cursor.execute('SELECT 1 FROM '+table+' WHERE organization_id=%s::uuid LIMIT 1',(org,))
        require(not cursor.fetchall())


def unique_pairs(pairs):
    result={}
    for key,value in pairs:
        require(key not in result); result[key]=value
    return result


def parse_plan(raw, expected_sha256):
    require(type(raw) is bytes and 0<len(raw)<=96*1024*1024)
    require(type(expected_sha256) is str and re.fullmatch('[0-9a-f]{64}',expected_sha256) and hmac.compare_digest(hashlib.sha256(raw).hexdigest(),expected_sha256))
    p=json.loads(raw,object_pairs_hook=unique_pairs)
    require(type(p) is dict and p.keys()=={'format','organization','snapshot','commitment','tables'} and p['format']=='AT-REHEARSAL-1')
    for key in ('organization','snapshot'):
        require(type(p[key]) is str and str(UUID(p[key]))==p[key] and UUID(p[key]).int!=0)
    require(type(p['commitment']) is str and re.fullmatch('[0-9a-f]{64}',p['commitment']))
    tables=p['tables']; require(type(tables) is dict and tables.keys()==COLUMNS.keys())
    n=0
    for t,rows in tables.items():
        require(type(rows) is list); n+=len(rows); require(n<=250000)
        for row in rows:
            row_tuple(t,row); require(row['organization_id']==p['organization'])
            if 'source_snapshot_id' in row: require(row['source_snapshot_id']==p['snapshot'])
    require([r['meta_value'] for r in tables['at_imported_source_meta'] if r['meta_key']=='dataset_kind']==['DEMO_LOCAL_ONLY'])
    validate_relations(tables)
    validate_registry(tables)
    validate_unique_and_memberships(tables)
    return p


def validate_relations(tables):
    """Reject impossible plans before connecting; PostgreSQL remains authoritative.

    Compare canonical values, not raw JSON spellings, and check the complete
    projection before following references (including the registry cycle).
    """
    indexes = {}
    def key(table, row, columns):
        return tuple(normalize(row[col], COLUMNS[table][col]) for col in columns)
    for table, rows in tables.items():
        seen = indexes[table] = set()
        nullable = NULLABLE_COLUMNS[table]
        for row in rows:
            require(all(value is not None or col in nullable for col, value in row.items()))
            identity = key(table, row, PRIMARY_KEYS[table])
            require(None not in identity and identity not in seen)
            seen.add(identity)
    for table, references in PROJECTED_FOREIGN_KEYS.items():
        for columns, target, target_columns in references:
            require(target_columns == PRIMARY_KEYS[target])
            for row in tables[table]:
                identity = key(table, row, columns)
                # SQL's default MATCH SIMPLE: a NULL component exempts the FK.
                if None not in identity:
                    require(identity in indexes[target])


def validate_unique_and_memberships(tables):
    """Mirror reviewed secondary keys and membership CHECKs, not Auth itself."""
    for table, constraints in UNIQUE_KEYS.items():
        for columns in constraints:
            seen = set()
            for row in tables[table]:
                identity = tuple(normalize(row[col], COLUMNS[table][col]) for col in columns)
                # Ordinary PostgreSQL UNIQUE permits multiple NULL keys.
                if None in identity:
                    continue
                require(identity not in seen)
                seen.add(identity)
    roots = set()
    for row in tables['at_memberships']:
        role = row['role']
        linked = row['linked_employee_id']
        require(role in ('super_admin', 'admin', 'supervisor'))
        if role == 'super_admin':
            require(linked is None and row['organization_id'] not in roots)
            roots.add(row['organization_id'])
        if role == 'supervisor' and row['active']:
            require(linked is not None)


REGISTRY_FK='at_employee_code_registry_organization_id_employee_id_fkey'


def validate_registry(tables):
    # Every current or historical code must already be reserved by its true owner.
    employees={r['id'] for r in tables['at_employees']}
    require(len(employees)==len(tables['at_employees']))
    registry={}
    for r in tables['at_employee_code_registry']:
        code=r['employee_code']
        require(type(code) is str and 1<=len(code.strip())<=128 and code not in registry)
        require(r['employee_id'] in employees and r['registered_at'] is not None)
        registry[code]=r['employee_id']
    for table, key in (('at_employees','id'),('at_employee_history','employee_id')):
        for row in tables[table]:
            require(row['employee_code'] in registry and registry[row['employee_code']]==row[key])


def verify_registry_fk(cursor):
    # Verify exact catalog identity and column order; reject duplicate names in public.
    # ALTER is transactional and only runs in the locked disposable rehearsal DB.
    cursor.execute("""SELECT contype='f' AND convalidated AND NOT condeferrable
      AND conrelid='public.at_employee_code_registry'::regclass
      AND confrelid='public.at_employees'::regclass
      AND conkey=ARRAY[(SELECT attnum FROM pg_attribute WHERE attrelid=conrelid AND attname='organization_id' AND NOT attisdropped),
                       (SELECT attnum FROM pg_attribute WHERE attrelid=conrelid AND attname='employee_id' AND NOT attisdropped)]
      AND confkey=ARRAY[(SELECT attnum FROM pg_attribute WHERE attrelid=confrelid AND attname='organization_id' AND NOT attisdropped),
                        (SELECT attnum FROM pg_attribute WHERE attrelid=confrelid AND attname='id' AND NOT attisdropped)]
      AND confupdtype='a' AND confdeltype='a' AND confmatchtype='s'
      FROM pg_constraint WHERE connamespace='public'::regnamespace AND conname=%s""",(REGISTRY_FK,))
    require(cursor.fetchall()==[(True,)])


def defer_registry_fk(cursor):
    verify_registry_fk(cursor)
    cursor.execute('ALTER TABLE public.at_employee_code_registry ALTER CONSTRAINT '+REGISTRY_FK+' DEFERRABLE INITIALLY IMMEDIATE')
    cursor.execute('SET CONSTRAINTS public.'+REGISTRY_FK+' DEFERRED')


def insert(cursor, table, row):
    cols=COLUMNS[table]
    cursor.execute('INSERT INTO public.'+table+' ('+', '.join(cols)+') VALUES ('+', '.join('%s::'+t for t in cols.values())+')', row_tuple(table,row))
    require(cursor.rowcount==1)


def verify_destination(cursor, org, database):
    # Lock before the first SELECT establishes the SERIALIZABLE snapshot.
    # Only the private rehearsal endpoint is permitted; identity and ownership
    # must still be checked before any DML or DDL.
    cursor.execute('LOCK TABLE '+', '.join(LOCKED_TABLES)+' IN SHARE ROW EXCLUSIVE MODE')
    # Require Unix socket, a dedicated database naming convention and an ordinary table owner.
    cursor.execute('SELECT current_database(), inet_server_addr() IS NULL, current_user = session_user, rolsuper, rolbypassrls FROM pg_roles WHERE rolname=current_user')
    require(cursor.fetchone()==(database,True,True,False,False))
    cursor.execute("SELECT n.nspname||'.'||c.relname, c.relkind, c.relowner = (SELECT oid FROM pg_roles WHERE rolname=current_user), c.relforcerowsecurity FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace WHERE n.nspname||'.'||c.relname=ANY(%s)", (list(LOCKED_TABLES),))
    require({r[0] for r in cursor.fetchall() if r[1:]==('r',True,False)}==set(LOCKED_TABLES))
    cursor.execute('SELECT active FROM public.at_organizations WHERE id=%s::uuid',(org,))
    require(cursor.fetchall()==[(False,)])
    for t in COLUMNS: require(not read_table(cursor,t,org,limit=0))
    require_no_operational_rows(cursor,org)


class RehearsalCleanupFailed(DestinationRejected):
    pass


def configure_transaction(cursor):
    cursor.execute('SET TRANSACTION ISOLATION LEVEL SERIALIZABLE')
    cursor.execute("SET LOCAL statement_timeout = '30s'")
    cursor.execute("SET LOCAL lock_timeout = '5s'")
    cursor.execute("SET LOCAL search_path = pg_catalog")


def cleanup(conn):
    try:
        try: conn.rollback()
        finally: conn.close()
    except Exception as exc:
        raise RehearsalCleanupFailed('rehearsal cleanup could not be confirmed') from exc


def verify_rollback(connect, options, org, database, registry_used):
    # A fresh transaction must see an empty target and the original FK definition.
    # Failure here is never retryable, even if its SQLSTATE would normally qualify.
    try:
        conn=connect(**options)
        try:
            with conn.cursor() as c:
                configure_transaction(c)
                verify_destination(c,org,database)
                if registry_used:
                    verify_registry_fk(c)
        finally:
            cleanup(conn)
    except Exception as exc:
        raise RehearsalCleanupFailed('independent rollback verification failed') from exc


def rehearse(raw, expected_sha256, *, database, socket_dir, connect=None, port=5432, user=None):
    """Rollback-only rehearsal; independently check the destination after cleanup.
    connect is an operator/test seam; never expose it through HTTP.
    """
    require(type(database) is str and re.fullmatch(r'altamam_rehearsal_[a-z0-9_]{1,40}',database))
    require(type(socket_dir) is str and Path(socket_dir).is_absolute() and Path(socket_dir).is_dir())
    require(type(port) is int and 1 <= port <= 65535)
    require(user is None or (type(user) is str and re.fullmatch(r'[a-z_][a-z0-9_]{0,62}',user)))
    plan=parse_plan(raw,expected_sha256); org=plan['organization']; tables=plan['tables']
    if connect is None:
        # libpq environment can override routing (PGHOSTADDR), service, role or startup options.
        require(not any(k.upper().startswith('PG') for k in os.environ))
        require(',' not in socket_dir and Path(socket_dir).resolve()==Path(socket_dir))
        info=Path(socket_dir).stat()
        require(hasattr(os,'geteuid') and info.st_uid==os.geteuid() and stat.S_IMODE(info.st_mode)&0o077==0)
        import psycopg
        connect=psycopg.connect
    options=dict(dbname=database,host=socket_dir,port=port,connect_timeout=5,autocommit=False)
    if user is not None: options['user']=user
    conn=connect(**options)
    target_verified=False
    registry_used=bool(tables['at_employee_code_registry'])
    try:
        try:
            with conn.cursor() as c:
                configure_transaction(c)
                verify_destination(c,org,database)
                target_verified=True
                if registry_used:
                    defer_registry_fk(c)
                for table in ORDER:
                    for row in tables[table]:
                        # Existing grant triggers prohibit adding members after freezing.
                        insert(c,table,dict(row,is_frozen=False) if table=='at_leave_permission_grants' else row)
                    if table=='at_employees' and registry_used:
                        c.execute('SET CONSTRAINTS public.'+REGISTRY_FK+' IMMEDIATE')
                    if table=='at_grant_member_periods':
                        for grant in tables['at_leave_permission_grants']:
                            if grant['is_frozen']:
                                c.execute('UPDATE public.at_leave_permission_grants SET is_frozen=true WHERE organization_id=%s::uuid AND id=%s::uuid AND is_frozen=false',(org,grant['id']))
                                require(c.rowcount==1)
                c.execute('SET CONSTRAINTS ALL IMMEDIATE')
                counts=reconcile(c,org,tables)
                require_no_operational_rows(c,org)
        finally:
            cleanup(conn)
    except BaseException as exc:
        if target_verified and not isinstance(exc,RehearsalCleanupFailed):
            verify_rollback(connect,options,org,database,registry_used)
        raise
    verify_rollback(connect,options,org,database,registry_used)
    return {'mode':'rollback-only-rehearsal','counts':counts,'write_authorized':False,
            'committed':False,'plan_sha256':expected_sha256,'readback_verified':True,
            'rollback_verified':True}


RETRYABLE_SQLSTATES=frozenset(('40001','40P01','55P03'))


def rehearse_with_retry(raw, expected_sha256, *, database, socket_dir, max_attempts=1, connect=None, sleep=time.sleep, port=5432, user=None):
    """Restart from the pinned plan, never from a partially applied row.
    Default is one attempt. Only serialization/deadlock/lock contention can retry;
    unknown connection outcomes and cleanup failure require operator review.
    """
    require(type(max_attempts) is int and 1<=max_attempts<=3)
    for attempt in range(1,max_attempts+1):
        try:
            result=rehearse(raw,expected_sha256,database=database,socket_dir=socket_dir,connect=connect,port=port,user=user)
            return dict(result,attempts=attempt)
        except Exception as exc:
            if isinstance(exc,DestinationRejected) or getattr(exc,'sqlstate',None) not in RETRYABLE_SQLSTATES or attempt==max_attempts:
                raise
            sleep(0.25*attempt)


def main():
    """Explicit host-only rehearsal command. Never used by the Android app."""
    import argparse
    import sys
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--plan',type=Path,required=True)
    parser.add_argument('--sha256',required=True)
    parser.add_argument('--database',required=True)
    parser.add_argument('--socket-dir',required=True)
    parser.add_argument('--port',type=int,default=5432)
    parser.add_argument('--user')
    parser.add_argument('--max-attempts',type=int,choices=(1,2,3),default=1)
    args=parser.parse_args()
    try:
        with args.plan.open('rb') as stream: raw=stream.read(96*1024*1024+1)
        result=rehearse_with_retry(raw,args.sha256,database=args.database,socket_dir=args.socket_dir,max_attempts=args.max_attempts,port=args.port,user=args.user)
        print(json.dumps(result,sort_keys=True))
        return 0
    except Exception:
        # Do not log SQL values, connection strings or imported personal data.
        print('FAIL: rollback-only migration rehearsal rejected',file=sys.stderr)
        return 2

if __name__=='__main__':
    raise SystemExit(main())
