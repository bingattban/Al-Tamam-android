"""Execute evidence predicates on SQLite; PostgreSQL runner checks the real script."""
from pathlib import Path
import re
import sqlite3
import unittest

ROOT = Path(__file__).resolve().parents[1]
SQL = (ROOT / 'tests/receipt_upgrade_preflight.sql').read_text()

class ReceiptUpgradePreflight(unittest.TestCase):
    def setUp(self):
        self.db = sqlite3.connect(':memory:')
        self.addCleanup(self.db.close)
        self.db.executescript('''
          create table rollover_provenance(organization_id,employee_id,official_date,status_id,revision,grant_id,audit_id);
          create table correction_receipts(organization_id,operation_id,actor_user_id,employee_id,official_date,new_status_id,revision,exceptional,audit_id);
          create table pending_resolution_receipts(organization_id,operation_id,actor_user_id,employee_id,first_date,through_date,reviewed_today,new_status_id,audit_id);
          create table at_attendance(organization_id,employee_id,official_date,revision,status_id);
          insert into correction_receipts values ('o','c','u','e',10,'p',3,0,'c_a');
          insert into pending_resolution_receipts values ('o','p','u','e',8,9,10,'p','p_a');
          insert into at_attendance values ('o','e',8,2,'p'),('o','e',9,2,'p'),('o','e',10,3,'p');
          create table attendance_receipts(organization_id,operation_id,actor_user_id,employee_id,audit_id);
          create table grant_receipts(organization_id,grant_id);
          create table grant_receipt_members(organization_id,grant_id,employee_id,audit_id);
          create table at_audit_logs(organization_id,id,actor_user_id,target_employee_id,action_name);
          create table at_leave_permission_grants(organization_id,id,is_frozen,created_by_user_id);
          create table at_leave_permission_members(organization_id,grant_id,employee_id);
          insert into attendance_receipts values ('o','op','u','e','a');
          insert into at_audit_logs values ('o','a','u','e','attendance_sync'),('o','b','u','e','grant_sync');
          insert into at_audit_logs values ('o','c_a','u','e','correction_sync'),('o','p_a','u','e','pending_resolution_sync');
          insert into grant_receipts values ('o','g');
          insert into at_leave_permission_grants values ('o','g',1,'u');
          insert into at_leave_permission_members values ('o','g','e');
          insert into grant_receipt_members values ('o','g','e','b');
          insert into rollover_provenance values ('o','e',7,'p',1,'g','r_a');
          insert into at_attendance values ('o','e',7,1,'p');
          insert into at_audit_logs values ('o','r_a','u','e','rollover_sync');
        ''')
    def count(self, variable):
        query = re.search(r'select count\(\*\) into '+variable+r' (from .*?);', SQL, re.S).group(1)
        query = 'select count(*) '+query.replace('at_private.','').replace('public.','')
        return self.db.execute(query).fetchone()[0]
    def test_attendance_evidence(self):
        self.assertEqual(self.count('invalid_attendance'),0)
        for field,bad,good in [('audit_id',None,'a'),('actor_user_id','wrong','u'),('employee_id','wrong','e'),('organization_id','wrong','o')]:
            self.db.execute(f'update attendance_receipts set {field}=?',(bad,))
            self.assertEqual(self.count('invalid_attendance'),1)
            self.db.execute(f'update attendance_receipts set {field}=?',(good,))
        self.db.execute("insert into attendance_receipts values ('o','op2','u','e','a')")
        self.assertEqual(self.count('invalid_attendance'),2)
    def test_grant_coverage_and_link_evidence(self):
        self.assertEqual((self.count('invalid_grants'),self.count('invalid_links')),(0,0))
        self.db.execute("insert into at_leave_permission_members values ('o','g','e2')")
        self.assertEqual(self.count('invalid_grants'),1)
        self.db.execute("delete from at_leave_permission_members where employee_id='e2'")
        for field,bad,good in [('actor_user_id','wrong','u'),('target_employee_id','wrong','e'),('action_name','wrong','grant_sync'),('organization_id','wrong','o')]:
            self.db.execute(f'update at_audit_logs set {field}=? where id=\'b\'',(bad,))
            self.assertEqual(self.count('invalid_links'),1)
            self.db.execute(f'update at_audit_logs set {field}=? where id=\'b\'',(good,))
        self.db.execute("delete from grant_receipt_members")
        self.assertEqual(self.count('invalid_grants'),1)
    def test_legacy_counts_and_fail_closed_contract(self):
        self.assertEqual(self.count('legacy_attendance'),1)
        self.assertEqual(self.count('legacy_grants'),1)
        self.assertIn('if not attendance_has_audit then',SQL)
        self.assertIn('if not grants_have_links then',SQL)
        self.assertIn('required relations missing',SQL)
        self.assertIn('begin transaction isolation level repeatable read read only;',SQL)
        self.assertIn('set local row_security = off;',SQL)
        self.assertIn('set local search_path = pg_catalog;',SQL)
        self.assertIn('raise exception \'receipt upgrade preflight: unresolved evidence\'',SQL)
        self.assertTrue(SQL.strip().endswith('rollback;'))
        self.assertNotRegex(SQL.lower(),r'\b(insert into|update\s+\w+\s+set|delete from|alter table|create table|grant execute)\b')
        self.assertIn("sql('-f', ROOT / 'tests' / 'receipt_upgrade_preflight.sql')",(ROOT/'tests/run_cloud_sql_checks.py').read_text())

    def test_correction_evidence_and_historical_revisions(self):
        self.assertEqual(self.count('invalid_corrections'),0)
        for revision,status,invalid in [(2,'p',1),(3,'a',1),(4,'a',0),(3,'p',0)]:
            self.db.execute("update at_attendance set revision=?,status_id=? where official_date=10",(revision,status))
            self.assertEqual(self.count('invalid_corrections'),invalid)
        for field,bad,good in [('actor_user_id','x','u'),('target_employee_id','x','e'),('organization_id','x','o'),('action_name','wrong','correction_sync')]:
            self.db.execute(f"update at_audit_logs set {field}=? where id='c_a'",(bad,))
            self.assertEqual(self.count('invalid_corrections'),1)
            self.db.execute(f"update at_audit_logs set {field}=? where id='c_a'",(good,))
        self.db.execute('update correction_receipts set exceptional=1')
        self.assertEqual(self.count('invalid_corrections'),1)
        self.db.execute("update at_audit_logs set action_name='exceptional_correction_sync' where id='c_a'")
        self.assertEqual(self.count('invalid_corrections'),0)
        self.db.execute("insert into correction_receipts values ('o','c2','u','e',10,'p',3,1,'c_a')")
        self.assertEqual(self.count('invalid_corrections'),2)

    def test_pending_evidence_and_distinct_days(self):
        self.assertEqual(self.count('invalid_pending'),0)
        for revision,status,invalid in [(1,'p',1),(2,'a',1),(3,'a',0),(2,'p',0)]:
            self.db.execute("update at_attendance set revision=?,status_id=? where official_date=9",(revision,status))
            self.assertEqual(self.count('invalid_pending'),invalid)
        self.db.execute("delete from at_attendance where official_date=9")
        self.db.execute("insert into at_attendance values ('o','e',8,2,'p'),('x','e',9,2,'p'),('o','x',9,2,'p')")
        self.assertEqual(self.count('invalid_pending'),1)
        self.db.execute("insert into at_attendance values ('o','e',9,2,'p')")
        self.assertEqual(self.count('invalid_pending'),0)
        for field,bad,good in [('actor_user_id','x','u'),('target_employee_id','x','e'),('organization_id','x','o'),('action_name','wrong','pending_resolution_sync')]:
            self.db.execute(f"update at_audit_logs set {field}=? where id='p_a'",(bad,))
            self.assertEqual(self.count('invalid_pending'),1)
            self.db.execute(f"update at_audit_logs set {field}=? where id='p_a'",(good,))
        for field,bad,good in [('first_date',None,8),('through_date',7,9),('reviewed_today',20,10),('reviewed_today',8,10)]:
            self.db.execute(f'update pending_resolution_receipts set {field}=?',(bad,))
            self.assertEqual(self.count('invalid_pending'),1)
            self.db.execute(f'update pending_resolution_receipts set {field}=?',(good,))
        self.db.execute("insert into pending_resolution_receipts values ('o','p2','u','e',8,9,10,'p','p_a')")
        self.assertEqual(self.count('invalid_pending'),2)

    def test_extended_gate_rejects_all_new_counters(self):
        for relation in ('at_private.correction_receipts','at_private.pending_resolution_receipts','public.at_attendance'):
            self.assertIn(f"to_regclass('{relation}') is null",SQL)
        failure=SQL[SQL.index('if legacy_attendance<>0'):SQL.index("raise exception 'receipt upgrade preflight: unresolved evidence'")]
        for counter in ('invalid_corrections','invalid_pending'):
            self.assertIn(counter+'<>0',failure)

    def test_rollover_evidence_and_later_correction(self):
        self.assertEqual(self.count('invalid_rollover'),0)
        for rev,status,bad in [(0,'p',1),(1,'a',1),(2,'a',0),(1,'p',0)]:
            self.db.execute('update at_attendance set revision=?,status_id=? where official_date=7',(rev,status))
            self.assertEqual(self.count('invalid_rollover'),bad)
        for field,bad,good in [('actor_user_id',None,'u'),('target_employee_id','other','e'),('action_name','wrong','rollover_sync'),('organization_id','wrong','o')]:
            self.db.execute(f"update at_audit_logs set {field}=? where id='r_a'",(bad,))
            self.assertEqual(self.count('invalid_rollover'),1)
            self.db.execute(f"update at_audit_logs set {field}=? where id='r_a'",(good,))
        self.db.execute("insert into rollover_provenance values ('o','e',8,'p',1,'g','r_a')")
        self.assertEqual(self.count('invalid_rollover'),2)

    def test_rollover_grant_evidence_legacy_and_linked(self):
        queries=re.findall(r'select count\(\*\) into invalid_rollover_grants (from .*?);',SQL,re.S)
        self.assertEqual(len(queries),2)
        def evaluate(q):
            return self.db.execute('select count(*) '+q.replace('at_private.','').replace('public.','')).fetchone()[0]
        self.assertEqual([evaluate(q) for q in queries],[1,0])
        self.db.execute("update at_audit_logs set target_employee_id='other' where id='b'")
        self.assertEqual(evaluate(queries[1]),1)
        self.db.execute('update rollover_provenance set grant_id=null')
        self.assertEqual([evaluate(q) for q in queries],[0,0])
        self.assertIn('or invalid_rollover<>0 or invalid_rollover_grants<>0 then',SQL)
