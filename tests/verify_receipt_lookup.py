from pathlib import Path
import re
import sqlite3
from contextlib import closing
import unittest

ROOT = Path(__file__).resolve().parents[1]
SQL = (ROOT/'server/schema_edit_conflict.sql').read_text()
BODY = SQL.split('create function at_private.lookup_attendance_receipt(',1)[1].split('end; $$;',1)[0]

class ReceiptLookupTests(unittest.TestCase):
    def test_read_contract(self):
        self.assertIn("security invoker set search_path = ''", BODY)
        self.assertNotRegex(BODY, r'(?im)^\s*(insert|update|delete|grant|alter)\b')
        self.assertNotIn('apply_attendance_sync', BODY)
        self.assertNotIn('attendance_edit_tickets', BODY)
        self.assertIn('return null; -- indistinguishable', BODY)
        self.assertEqual(BODY.count('require_verified_context('), 3)
        self.assertIn('require_active_role', BODY)
        self.assertIn('s.user_id=actor and s.employee_id=p_employee', BODY)
        self.assertIn('p_expected::text,p_digest', BODY)
        self.assertIn('p_expected+1', BODY)
        self.assertIn("from public,anon,authenticated,service_role,supabase_auth_admin;", SQL.split('revoke all on function at_private.lookup_attendance_receipt',1)[1].split(';',1)[0]+';')

    def test_exact_owned_receipt_selection(self):
        q = 'select x.* '+BODY.split('select x.* into r ',1)[1].split(';',1)[0]
        q=q.replace('at_private.','')
        for name in ('p_org','p_operation','actor','p_employee','p_date','p_expected','p_digest'):
            q=re.sub(r'(?<==)'+name+r'\b', ':'+name, q)
        args=dict(p_org='O',p_operation='P',actor='A',p_employee='E',p_date='D',p_expected=1,p_digest='H')
        with closing(sqlite3.connect(':memory:')) as db:
            db.execute('create table attendance_receipts(organization_id,operation_id,actor_user_id,employee_id,official_date,expected_revision,content_digest)')
            db.execute('insert into attendance_receipts values(?,?,?,?,?,?,?)', tuple(args.values()))
            self.assertEqual(len(db.execute(q,args).fetchall()),1)
            for k in args:
                with self.subTest(k=k):
                    self.assertEqual(db.execute(q,args|{k:'wrong'}).fetchall(),[])

    def test_audit_and_current_revision_predicates(self):
        conditions=re.findall(r'not exists\((select 1 from public\.at_(?:attendance|audit_logs).*?)\)(?=\s+(?:or not exists|then))',BODY,re.S)
        self.assertEqual(len(conditions),2)
        queries=[]
        for q in conditions:
            q=q.replace('public.','').replace('r.revision',':revision').replace('r.status_id',':status').replace('r.audit_id',':audit')
            for name in ('p_org','p_employee','p_date','actor'):
                q=re.sub(r'(?<==)'+name+r'\b', ':'+name, q)
            queries.append(q)
        args=dict(p_org='O',p_employee='E',p_date='D',actor='A',revision=2,status='S',audit='L')
        with closing(sqlite3.connect(':memory:')) as db:
            db.executescript("create table at_attendance(organization_id,employee_id,official_date,revision,status_id); create table at_audit_logs(organization_id,id,actor_user_id,target_employee_id,action_name); insert into at_attendance values('O','E','D',2,'S'); insert into at_audit_logs values('O','L','A','E','attendance_sync');")
            self.assertTrue(all(db.execute(q,args).fetchone() for q in queries))
            db.execute("update at_attendance set revision=3,status_id='new'")
            self.assertTrue(db.execute(queries[0],args).fetchone())
            db.execute('update at_attendance set revision=2')
            self.assertIsNone(db.execute(queries[0],args).fetchone())
            db.execute("update at_audit_logs set action_name='wrong'")
            self.assertIsNone(db.execute(queries[1],args).fetchone())

    def test_postgres_fixture_contract(self):
        fixture=(ROOT/'server/test_schema_edit_conflict.sql').read_text()
        for label in ('lookup receipt mismatch','foreign actor lookup leaked','missing receipt lookup leaked','bad lookup fingerprint accepted','unscoped lookup accepted','wrong lookup audit accepted','lookup mutated audit','later revision lookup failed','revoked lookup accepted','pruned ticket lookup failed'):
            self.assertIn(label,fixture)
        self.assertTrue(fixture.strip().endswith('rollback;'))
