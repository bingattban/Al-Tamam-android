import copy
import hashlib
import json
import re
import sys
import tempfile
import unittest
from pathlib import Path
from uuid import UUID
from datetime import date, datetime, timezone
from unittest.mock import Mock, patch
sys.path.insert(0,str(Path(__file__).resolve().parents[1]/'server'))
from migration_destination_contract import COLUMNS, PRIMARY_KEYS, NULLABLE_COLUMNS, PROJECTED_FOREIGN_KEYS, UNIQUE_KEYS
from migration_destination_read import DestinationRejected, normalize, read_table, reconcile
from migration_destination_write import parse_plan, rehearse, rehearse_with_retry, RehearsalCleanupFailed, REGISTRY_FK, ORDER, insert, UNPROJECTED_ORG_TABLES, LOCKED_TABLES, validate_unique_and_memberships

ORG=str(UUID(int=1)); SNAP=str(UUID(int=2)); ID=str(UUID(int=3))

def fixture():
    tables={t:[] for t in COLUMNS}
    tables['at_shifts']=[dict(organization_id=ORG,id=ID,name="وردية ' صباحية")]
    tables['at_imported_source_meta']=[dict(organization_id=ORG,source_snapshot_id=SNAP,meta_key='dataset_kind',meta_value='DEMO_LOCAL_ONLY')]
    return dict(format='AT-REHEARSAL-1',organization=ORG,snapshot=SNAP,commitment='a'*64,tables=tables)

def encode(plan):
    raw=json.dumps(plan,ensure_ascii=False).encode(); return raw,hashlib.sha256(raw).hexdigest()

def registry_fixture():
    p=fixture(); t=p['tables']
    t['at_employees']=[dict(organization_id=ORG,id=ID,employee_code='0007',full_name='اسم تجريبي',rank='',shift_id=ID,joined_date='2020-01-01',removed_date=None,active=True)]
    t['at_employee_code_registry']=[dict(organization_id=ORG,employee_code=code,employee_id=ID,registered_at='2020-01-01T00:00:00+00:00') for code in ('0007','0006')]
    t['at_employee_history']=[dict(organization_id=ORG,employee_id=ID,effective_date='2020-01-01',revision=1,employee_code='0006',full_name='اسم تجريبي',rank='',shift_id=ID)]
    return p

class TransientError(Exception):
    def __init__(self,state): self.sqlstate=state

class FaultCursorFactory:
    @staticmethod
    def cursor(state):
        c=Cursor(); execute=c.execute
        def fault(sql,params=None):
            if sql.startswith('INSERT INTO public.at_shifts'): raise TransientError(state)
            return execute(sql,params)
        c.execute=fault;return c

class Cursor:
    """DB-API test double: materializes rows independently of the reconciliation input."""
    def __init__(self): self.tables={t:[] for t in COLUMNS}; self.sql=[]; self.rows=[]; self.rowcount=0; self.active=False; self.alter=False; self.operational={}; self.operational_on_insert=None
    def __enter__(self): return self
    def __exit__(self,*args): pass
    def execute(self,sql,params=None):
        self.sql.append((sql,params)); self.rows=[]
        if sql.startswith('SELECT current_database'): self.rows=[('altamam_rehearsal_test',True,True,False,False)]
        elif sql.startswith("SELECT n.nspname||"): self.rows=[(t,'r',True,False) for t in LOCKED_TABLES]
        elif sql.startswith('SELECT contype='):
            self.rows=[(not getattr(self,'bad_fk',False),)]
        elif sql.startswith('SELECT active'): self.rows=[(self.active,)]
        elif sql.startswith('SELECT 1 FROM '):
            table=sql.split()[3]; self.rows=list(self.operational.get((table,params[0]),[]))
        elif sql.startswith('INSERT INTO public.'):
            t=sql.split()[2].split('.')[1]; self.tables[t].append(tuple(params)); self.rowcount=1
            if self.operational_on_insert: self.operational[(self.operational_on_insert,ORG)]=[(1,)]
        elif sql.startswith('SELECT ') and ' FROM public.' in sql:
            t=sql.split(' FROM public.')[1].split()[0]; self.rows=list(self.tables[t])
            if ' LIMIT ' in sql: self.rows=self.rows[:params[-1]]
            if self.alter and t=='at_shifts' and self.rows: self.rows=[(ORG,ID,'changed')]
    def fetchone(self): return self.rows.pop(0) if self.rows else None
    def fetchall(self): result=self.rows;self.rows=[];return result
    def fetchmany(self,n): result=self.rows[:n];self.rows=self.rows[n:];return result

def connection(cursor=None):
    conn=Mock();conn.cursor.return_value=cursor if cursor is not None else Cursor()
    return conn


class RehearsalTests(unittest.TestCase):
    def test_contract_order(self): self.assertEqual(len(COLUMNS),30); self.assertEqual(set(ORDER),set(COLUMNS)); self.assertLess(ORDER.index('at_employees'),ORDER.index('at_employee_history'))
    def test_plan_pin_and_scope(self):
        self.assertEqual(parse_plan(*encode(fixture())),fixture())
        raw,pin=encode(fixture())
        with self.assertRaises(DestinationRejected): parse_plan(raw+b' ',pin)
        for mutate in (lambda p:p['tables'].pop('at_months'),lambda p:p['tables']['at_shifts'][0].update(organization_id=ID),lambda p:p['tables']['at_shifts'][0].update(extra=1),lambda p:p['tables']['at_imported_source_meta'][0].update(source_snapshot_id=ID),lambda p:p['tables']['at_imported_source_meta'][0].update(meta_value='PRODUCTION')):
            p=fixture();mutate(p)
            with self.assertRaises(DestinationRejected):parse_plan(*encode(p))
    def test_relational_contract_matches_reviewed_sql(self):
        seen=set()
        split=lambda text:tuple(part.strip() for part in text.split(','))
        for path in (Path(__file__).resolve().parents[1]/'server').glob('schema*.sql'):
            for table, body in re.findall(r'create table\s+public\.(\w+)\s*\((.*?)\n\);',path.read_text(),re.I|re.S):
                if table not in COLUMNS: continue
                seen.add(table)
                self.assertEqual(PRIMARY_KEYS[table],split(re.search(r'primary key\s*\(([^)]*)\)',body,re.I).group(1)))
                # Split SQL definitions only at top-level commas, ignoring quoted literals.
                parts=[]; depth=0; quoted=False; start=0
                for i,char in enumerate(body):
                    if char=="'": quoted=not quoted
                    if not quoted:
                        if char=='(': depth+=1
                        elif char==')': depth-=1
                        elif char==',' and depth==0:
                            parts.append(body[start:i].strip()); start=i+1
                parts.append(body[start:].strip())
                defs={part.split()[0]:part for part in parts if part.split() and part.split()[0] in COLUMNS[table]}
                self.assertEqual(set(defs),set(COLUMNS[table]))
                self.assertEqual(set(NULLABLE_COLUMNS[table]),{col for col,definition in defs.items() if not re.search(r'\bnot null\b',definition,re.I)})
                refs=tuple((split(src),target,split(dst)) for src,target,dst in re.findall(r'foreign key\s*\(([^)]*)\)\s*references\s+public\.(\w+)\s*\(([^)]*)\)',body,re.I) if target in COLUMNS)
                self.assertEqual(PROJECTED_FOREIGN_KEYS[table],refs)
        self.assertEqual(seen,set(COLUMNS))

    def test_secondary_unique_contract_matches_sql(self):
        found = {}
        for path in (Path(__file__).resolve().parents[1]/'server').glob('schema*.sql'):
            for table, body in re.findall(r'create table\s+public\.(\w+)\s*\((.*?)\n\);',path.read_text(),re.I|re.S):
                if table not in COLUMNS: continue
                keys = tuple(tuple(c.strip() for c in cols.split(',')) for cols in re.findall(r'\bunique\s*\(([^)]*)\)',body,re.I))
                if keys: found[table] = keys
        self.assertEqual(found, UNIQUE_KEYS)
        sql=(Path(__file__).resolve().parents[1]/'server'/'schema.sql').read_text()
        self.assertIn("create unique index at_one_root_per_org on public.at_memberships(organization_id) where role = 'super_admin';",sql)

    def test_each_secondary_unique_key_rejects_duplicate(self):
        samples={'uuid':ID,'text':'value','date':'2024-01-01','bigint':1,'integer':1,'boolean':True,'timestamptz':'2024-01-01T00:00:00Z','time(0)':'00:00'}
        for table, keys in UNIQUE_KEYS.items():
            for key in keys:
                with self.subTest(table=table,key=key):
                    tables=fixture()['tables']
                    row={col:samples[typ] for col,typ in COLUMNS[table].items()}
                    tables[table]=[row,dict(row)]
                    with self.assertRaises(DestinationRejected): validate_unique_and_memberships(tables)

    def test_secondary_unique_rejected_before_connection(self):
        plan=fixture(); plan['tables']['at_shifts'].append(dict(plan['tables']['at_shifts'][0],id=str(UUID(int=99))))
        connect=Mock()
        with tempfile.TemporaryDirectory() as folder, self.assertRaises(DestinationRejected):
            rehearse(*encode(plan),database='altamam_rehearsal_test',socket_dir=folder,connect=connect)
        connect.assert_not_called()
        plan['tables']['at_shifts'][1]['name']='Different'
        self.assertEqual(parse_plan(*encode(plan)),plan)

    def test_membership_roles_and_single_root(self):
        base=dict(organization_id=ORG,user_id=ID,role='super_admin',linked_employee_id=None,active=True)
        for rows in ([base,dict(base,user_id=str(UUID(int=99)),active=False)], [dict(base,role='owner')], [dict(base,linked_employee_id=ID)], [dict(base,role='supervisor')]):
            plan=registry_fixture(); plan['tables']['at_memberships']=rows
            with self.assertRaises(DestinationRejected): parse_plan(*encode(plan))
        for row in (base,dict(base,role='supervisor',active=False),dict(base,role='supervisor',linked_employee_id=ID),dict(base,role='admin')):
            plan=registry_fixture(); plan['tables']['at_memberships']=[row]
            self.assertEqual(parse_plan(*encode(plan)),plan)

    def test_duplicate_primary_keys_rejected_before_connect(self):
        for table in ('at_shifts','at_employee_history','at_imported_source_meta'):
            plan=registry_fixture(); rows=plan['tables'][table]
            duplicate=dict(rows[0]); rows.append(duplicate)
            connect=Mock()
            with self.subTest(table=table), tempfile.TemporaryDirectory() as folder, self.assertRaises(DestinationRejected):
                try: rehearse(*encode(plan),database='altamam_rehearsal_test',socket_dir=folder,connect=connect)
                finally: connect.assert_not_called()
        plan=fixture(); plan['tables']['at_shifts'][0]['id']='aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa'
        plan['tables']['at_shifts'].append(dict(plan['tables']['at_shifts'][0],id='AAAAAAAA-AAAA-AAAA-AAAA-AAAAAAAAAAAA'))
        with self.assertRaises(DestinationRejected): parse_plan(*encode(plan))

    def test_required_null_and_nullable_column(self):
        for table,col in [('at_shifts','name'),('at_employees','active'),('at_employee_history','revision')]:
            plan=registry_fixture(); plan['tables'][table][0][col]=None
            with self.subTest(table=table,col=col), self.assertRaises(DestinationRejected): parse_plan(*encode(plan))
        plan=registry_fixture()
        self.assertIsNone(parse_plan(*encode(plan))['tables']['at_employees'][0]['removed_date'])

    def test_internal_foreign_keys_rejected_before_connect(self):
        for table,col in [('at_employees','shift_id'),('at_employee_history','employee_id'),('at_employee_history','shift_id')]:
            plan=registry_fixture(); plan['tables'][table][0][col]=str(UUID(int=99))
            connect=Mock()
            with self.subTest(table=table,col=col), tempfile.TemporaryDirectory() as folder, self.assertRaises(DestinationRejected):
                try: rehearse(*encode(plan),database='altamam_rehearsal_test',socket_dir=folder,connect=connect)
                finally: connect.assert_not_called()
        # Historical evidence may refer to a source identity, not a live account.
        plan=registry_fixture(); plan['tables']['at_memberships']=[dict(organization_id=ORG,user_id=ID,role='super_admin',linked_employee_id=None,active=True)]
        self.assertIsNone(parse_plan(*encode(plan))['tables']['at_memberships'][0]['linked_employee_id'])

    def test_duplicate_json_keys(self):
        raw=b'{"format":"x","format":"y"}'
        with self.assertRaises(DestinationRejected):parse_plan(raw,hashlib.sha256(raw).hexdigest())
    def test_type_preservation(self):
        self.assertEqual(normalize('2026-11-30T03:00:00+03:00','timestamptz'),normalize(datetime(2026,11,30,tzinfo=timezone.utc),'timestamptz'))
        self.assertEqual(normalize(date(2026,11,30),'date'),'2026-11-30')
        self.assertEqual(normalize('0007','text'),'0007')
        with self.assertRaises(DestinationRejected):normalize(True,'bigint')
        with self.assertRaises(DestinationRejected):normalize(1,'boolean')
    def test_independent_readback_detects_changed_and_extra_rows(self):
        c=Cursor(); p=fixture()
        for table,rows in p['tables'].items():
            for row in rows:insert(c,table,row)
        self.assertEqual(reconcile(c,ORG,p['tables'])['at_shifts'],1)
        c.alter=True
        with self.assertRaises(DestinationRejected):reconcile(c,ORG,p['tables'])
        c.alter=False;c.tables['at_shifts'].append((ORG,ID,'extra'))
        with self.assertRaises(DestinationRejected):reconcile(c,ORG,p['tables'])
    def run_case(self,c,db='altamam_rehearsal_test'):
        conn=Mock();conn.cursor.return_value=c
        with tempfile.TemporaryDirectory() as tmp:
            try:return rehearse(*encode(fixture()),database=db,socket_dir=tmp,connect=Mock(side_effect=[conn,connection()]))
            finally:conn.commit.assert_not_called()
    def test_locks_precede_first_snapshot_on_both_connections(self):
        first,check=connection(),connection()
        with tempfile.TemporaryDirectory() as tmp:
            rehearse(*encode(fixture()),database='altamam_rehearsal_test',socket_dir=tmp,connect=Mock(side_effect=[first,check]))
        for conn in (first,check):
            statements=[sql for sql,_ in conn.cursor.return_value.sql]
            lock=next(i for i,sql in enumerate(statements) if sql.startswith('LOCK TABLE '))
            first_read=next(i for i,sql in enumerate(statements) if sql.startswith('SELECT '))
            self.assertLess(lock,first_read)
            for table in LOCKED_TABLES:
                self.assertIn(table,statements[lock])

    def test_unprojected_inventory_matches_pinned_sql(self):
        found=set()
        for path in (Path(__file__).resolve().parents[1]/'server').glob('schema*.sql'):
            for name, body in re.findall(r'create table\s+([\w.]+)\s*\((.*?)\n\);',path.read_text(),re.I|re.S):
                if re.search(r'\borganization_id\s+uuid\b',body,re.I): found.add(name)
        self.assertEqual(found-{'public.'+t for t in COLUMNS},set(UNPROJECTED_ORG_TABLES))

    def test_unprojected_target_rows_rejected_before_writes(self):
        for table in UNPROJECTED_ORG_TABLES:
            with self.subTest(table=table):
                c=Cursor(); c.operational[(table,ORG)]=[(1,)]
                with self.assertRaises(DestinationRejected): self.run_case(c)
                self.assertFalse(any(sql.startswith(('INSERT','ALTER','UPDATE')) for sql,_ in c.sql))
        c=Cursor(); c.operational[(UNPROJECTED_ORG_TABLES[0],ID)]=[(1,)]
        self.assertTrue(self.run_case(c)['rollback_verified'])

    def test_unexpected_operational_side_effects_and_rollback_residue_rejected(self):
        c=Cursor(); c.operational_on_insert=UNPROJECTED_ORG_TABLES[0]
        with self.assertRaises(DestinationRejected): self.run_case(c)
        check=Cursor(); check.operational[(UNPROJECTED_ORG_TABLES[-1],ORG)]=[(1,)]
        with tempfile.TemporaryDirectory() as folder:
            with self.assertRaises(RehearsalCleanupFailed):
                rehearse(*encode(fixture()),database='altamam_rehearsal_test',socket_dir=folder,connect=Mock(side_effect=[connection(),connection(check)]))

    def test_temporal_precision_is_lossless(self):
        self.assertEqual(normalize('2024-01-01T03:00:00.123456+03:00','timestamptz'),'2024-01-01T00:00:00.123456+00:00')
        self.assertEqual(normalize('03:00','time(0)'),'03:00:00')
        for raw,kind in [('2024-01-01T00:00:00.0000001Z','timestamptz'),('2024-01-01T00:00:00+00:00:00.0000001','timestamptz'),('00:00:00.0000001','time(0)'),('00:00.5','time(0)')]:
            with self.subTest(raw=raw), self.assertRaises(DestinationRejected): normalize(raw,kind)
        plan=registry_fixture(); plan['tables']['at_employee_code_registry'][0]['registered_at']='2024-01-01T00:00:00.0000001Z'
        with self.assertRaises(DestinationRejected): parse_plan(*encode(plan))

    def test_rollback_only_success(self):
        c=Cursor();conn=Mock();conn.cursor.return_value=c
        with tempfile.TemporaryDirectory() as tmp:
            result=rehearse(*encode(fixture()),database='altamam_rehearsal_test',socket_dir=tmp,connect=Mock(side_effect=[conn,connection()]))
        self.assertFalse(result['committed']);self.assertFalse(result['write_authorized']);conn.rollback.assert_called();conn.close.assert_called_once();conn.commit.assert_not_called()
        self.assertTrue(any('وردية' in str(params) and 'وردية' not in sql for sql,params in c.sql))
    def test_reject_active_nonempty_or_wrong_database(self):
        c=Cursor();c.active=True
        with self.assertRaises(DestinationRejected):self.run_case(c)
        c=Cursor();c.tables['at_shifts']=[(ORG,ID,'old')]
        with self.assertRaises(DestinationRejected):self.run_case(c)
        with self.assertRaises(DestinationRejected):self.run_case(Cursor(),'production')
    def test_reconciliation_failure_rolls_back(self):
        c=Cursor();c.alter=True;conn=Mock();conn.cursor.return_value=c
        with tempfile.TemporaryDirectory() as tmp:
            with self.assertRaises(DestinationRejected):rehearse(*encode(fixture()),database='altamam_rehearsal_test',socket_dir=tmp,connect=Mock(side_effect=[conn,connection()]))
        conn.rollback.assert_called();conn.close.assert_called_once();conn.commit.assert_not_called()

    def test_registry_preserves_original_dates_before_triggers(self):
        c=Cursor();conn=Mock();conn.cursor.return_value=c
        with tempfile.TemporaryDirectory() as tmp:
            result=rehearse(*encode(registry_fixture()),database='altamam_rehearsal_test',socket_dir=tmp,connect=Mock(side_effect=[conn,connection()]))
        sql=[x[0] for x in c.sql]
        def index(prefix): return next(i for i,x in enumerate(sql) if x.startswith(prefix))
        self.assertLess(index('ALTER TABLE public.at_employee_code_registry'),index('INSERT INTO public.at_employee_code_registry'))
        self.assertLess(index('INSERT INTO public.at_employee_code_registry'),index('INSERT INTO public.at_employees'))
        self.assertLess(index('INSERT INTO public.at_employees'),index('SET CONSTRAINTS public.'+REGISTRY_FK+' IMMEDIATE'))
        self.assertEqual(result['counts']['at_employee_code_registry'],2)
        self.assertTrue(all(row[-1]=='2020-01-01T00:00:00+00:00' for row in c.tables['at_employee_code_registry']))
        conn.commit.assert_not_called();conn.rollback.assert_called_once()

    def test_registry_rejects_missing_wrong_duplicate_or_orphan_owner(self):
        for change in (lambda t:t['at_employee_code_registry'].pop(),lambda t:t['at_employee_code_registry'][0].update(employee_id=ORG),lambda t:t['at_employee_code_registry'].append(t['at_employee_code_registry'][0]),lambda t:t['at_employee_code_registry'][0].update(registered_at=None)):
            with self.subTest(change=change):
                p=registry_fixture();change(p['tables'])
                with self.assertRaises(DestinationRejected):parse_plan(*encode(p))

    def test_bad_registry_constraint_rejected_before_ddl(self):
        c=Cursor();c.bad_fk=True;conn=Mock();conn.cursor.return_value=c
        with tempfile.TemporaryDirectory() as tmp:
            with self.assertRaises(DestinationRejected):rehearse(*encode(registry_fixture()),database='altamam_rehearsal_test',socket_dir=tmp,connect=Mock(side_effect=[conn,connection()]))
        self.assertFalse(any(sql.startswith('ALTER TABLE') for sql,_ in c.sql));conn.rollback.assert_called_once()

    def test_retry_restarts_from_empty_destination(self):
        first=Mock();first.cursor.return_value=FaultCursorFactory.cursor('40001')
        second=connection();check1=connection();check2=connection();connect=Mock(side_effect=[first,check1,second,check2]);sleep=Mock()
        with tempfile.TemporaryDirectory() as tmp:
            result=rehearse_with_retry(*encode(fixture()),database='altamam_rehearsal_test',socket_dir=tmp,connect=connect,max_attempts=2,sleep=sleep)
        self.assertEqual(result['attempts'],2);self.assertEqual(connect.call_count,4);sleep.assert_called_once_with(.25)
        for conn in (first,check1,second,check2):conn.rollback.assert_called_once();conn.close.assert_called_once();conn.commit.assert_not_called()
        self.assertTrue(any(s.startswith('LOCK TABLE') for s,_ in second.cursor.return_value.sql))

    def test_retry_is_bounded_and_nontransient_never_retried(self):
        for state,expected in [('40P01',3),('55P03',3),('23503',1),('08006',1)]:
            with self.subTest(state=state):
                connections=[]
                def make(**kw):
                    c=connection(FaultCursorFactory.cursor(state) if len(connections)%2==0 else Cursor());connections.append(c);return c
                connect=Mock(side_effect=make)
                with tempfile.TemporaryDirectory() as tmp:
                    with self.assertRaises(TransientError):rehearse_with_retry(*encode(fixture()),database='altamam_rehearsal_test',socket_dir=tmp,connect=connect,max_attempts=3,sleep=lambda _:None)
                self.assertEqual(connect.call_count,expected*2)

    def test_cleanup_uncertainty_blocks_retry(self):
        for failure in ('rollback','close'):
            conn=Mock();conn.cursor.return_value=FaultCursorFactory.cursor('40001');getattr(conn,failure).side_effect=TransientError('40001');connect=Mock(return_value=conn)
            with tempfile.TemporaryDirectory() as tmp:
                with self.assertRaises(RehearsalCleanupFailed):rehearse_with_retry(*encode(fixture()),database='altamam_rehearsal_test',socket_dir=tmp,connect=connect,max_attempts=3,sleep=lambda _:None)
            connect.assert_called_once();conn.close.assert_called_once();conn.commit.assert_not_called()

    def test_success_requires_new_connection_and_pinned_report(self):
        first,check=connection(),connection();connect=Mock(side_effect=[first,check])
        raw,pin=encode(fixture())
        with tempfile.TemporaryDirectory() as tmp:
            result=rehearse_with_retry(raw,pin,database='altamam_rehearsal_test',socket_dir=tmp,connect=connect)
        self.assertEqual(result['plan_sha256'],pin)
        self.assertTrue(result['readback_verified'] and result['rollback_verified'])
        self.assertEqual(result['attempts'],1)
        self.assertEqual(connect.call_count,2)
        for c in (first,check):
            c.rollback.assert_called_once();c.close.assert_called_once();c.commit.assert_not_called()
        self.assertFalse(any(sql.startswith(('INSERT','UPDATE','ALTER')) for sql,_ in check.cursor.return_value.sql))

    def test_persisted_rows_or_fk_drift_block_success(self):
        for problem in ('rows','fk'):
            with self.subTest(problem=problem):
                c=Cursor()
                if problem=='rows': c.tables['at_shifts']=[(ORG,ID,'leftover')]
                else: c.bad_fk=True
                connect=Mock(side_effect=[connection(),connection(c)])
                with tempfile.TemporaryDirectory() as tmp:
                    with self.assertRaises(RehearsalCleanupFailed):
                        rehearse_with_retry(*encode(registry_fixture()),database='altamam_rehearsal_test',socket_dir=tmp,connect=connect,max_attempts=3)
                self.assertEqual(connect.call_count,2)

    def test_retry_blocked_when_independent_verification_unavailable(self):
        for failure in (TransientError('40001'), OSError('offline')):
            connect=Mock(side_effect=[connection(FaultCursorFactory.cursor('40001')),failure])
            with tempfile.TemporaryDirectory() as tmp:
                with self.assertRaises(RehearsalCleanupFailed):
                    rehearse_with_retry(*encode(fixture()),database='altamam_rehearsal_test',socket_dir=tmp,connect=connect,max_attempts=3)
            self.assertEqual(connect.call_count,2)

if __name__=='__main__':unittest.main()
