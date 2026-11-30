"""Source contract and executable predicate probes; PostgreSQL fixture is separate."""
from pathlib import Path
import re
import sqlite3
import unittest
from contextlib import closing

ROOT = Path(__file__).resolve().parents[1]
SYNC = (ROOT/'server/schema_sync.sql').read_text()
EDIT = (ROOT/'server/schema_edit_conflict.sql').read_text()
FENCE = EDIT.split('create function at_private.fence_attendance_operation(',1)[1].split('end; $$;',1)[0]

class AttendanceFenceTests(unittest.TestCase):
    def test_same_exclusive_lock_before_read_and_write(self):
        lock = 'in share row exclusive mode nowait;'
        self.assertLess(SYNC.index(lock), SYNC.index('attendance operation fenced'))
        self.assertLess(SYNC.index('attendance operation fenced'), SYNC.index('insert into public.at_attendance'))
        self.assertLess(FENCE.index(lock), FENCE.index('lookup_attendance_receipt'))
        self.assertLess(FENCE.index('lookup_attendance_receipt'), FENCE.index('insert into at_private.attendance_operation_fences'))
        for sql in (SYNC,FENCE):
            self.assertIn("current_setting('transaction_isolation') <> 'read committed'",sql)

    def test_actor_scoped_guard(self):
        query = re.search(r'if exists\((select 1 from at_private.attendance_operation_fences.*?)\) then',SYNC,re.S).group(1)
        query = query.replace('at_private.','').replace('=p_org','=:org').replace('=p_actor','=:actor').replace('=p_operation','=:op')
        with closing(sqlite3.connect(':memory:')) as db:
            db.executescript("create table attendance_operation_fences(organization_id,actor_user_id,operation_id,primary key(organization_id,actor_user_id,operation_id)); insert into attendance_operation_fences values('O','A','P');")
            base=dict(org='O',actor='A',op='P')
            self.assertIsNotNone(db.execute(query,base).fetchone())
            for key in base:
                self.assertIsNone(db.execute(query,base|{key:'other'}).fetchone())

    def test_private_immutable_and_no_attendance_write(self):
        self.assertIn('primary key (organization_id, actor_user_id, operation_id)',SYNC)
        self.assertIn('alter table at_private.attendance_operation_fences enable row level security',SYNC)
        self.assertIn('before update or delete on at_private.attendance_operation_fences',SYNC)
        self.assertIn('from public, anon, authenticated, service_role, supabase_auth_admin;',SYNC)
        self.assertIn('security invoker set search_path',FENCE)
        self.assertNotIn('apply_attendance_sync',FENCE)
        self.assertEqual(FENCE.count('insert into '),1)
        self.assertNotRegex(FENCE,r'(?im)^\s*(update|delete|grant)\b')
        self.assertIn("'result','committed','receipt',receipt",FENCE)
        self.assertIn("'result','fenced'",FENCE)
        self.assertIn('receipt is not null or f.employee_id is distinct from p_employee',FENCE)
        self.assertEqual(FENCE.count('require_verified_context'),3)

    def test_fixture_contract(self):
        fixture=(ROOT/'server/test_schema_edit_conflict.sql').read_text()
        for label in ('fence identity mismatch','fence replay mismatch','delayed fenced ticket accepted','fenced writer accepted','fence deletion accepted','unscoped fence accepted','forged fence accepted','foreign receipt leaked through fence','fence mutated attendance','fence exposed to client','committed request fenced'):
            self.assertIn(label,fixture)
        self.assertTrue(fixture.strip().endswith('rollback;'))
