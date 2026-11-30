import hashlib
import pathlib
import re
import struct
import unittest

ROOT = pathlib.Path(__file__).resolve().parents[1]
SQL = (ROOT / 'server/schema_sync.sql').read_text().lower()
FIXTURE = (ROOT / 'server/test_schema_sync.sql').read_text().lower()


def framed_digest(*fields):
    chunks = [field.encode('utf-8') for field in fields]
    return hashlib.sha256(b''.join(struct.pack('>I', len(chunk)) + chunk for chunk in chunks)).hexdigest()


class CloudSyncSchemaContract(unittest.TestCase):
    def test_pilot_is_private_and_owner_only(self):
        self.assertIn('revoke all on schema at_private from public, anon, authenticated, service_role;', SQL)
        self.assertIn('revoke all on table at_private.attendance_receipts from public, anon, authenticated, service_role;', SQL)
        self.assertIn('alter table at_private.attendance_receipts enable row level security;', SQL)
        self.assertNotRegex(SQL, r'(?m)^grant\s|security\s+definer')
        self.assertEqual(SQL.count("security invoker set search_path = ''"), 2)
        self.assertIn('from public, anon, authenticated, service_role;\ncommit;', SQL)

    def test_receipt_constraints(self):
        self.assertIn('primary key (organization_id, operation_id)', SQL)
        self.assertIn('revision > 0 and revision - 1 = expected_revision', SQL)
        self.assertIn('foreign key (organization_id, employee_id, official_date) references public.at_attendance', SQL)
        self.assertIn('foreign key (organization_id, actor_user_id) references public.at_memberships', SQL)
        self.assertIn('before update or delete on at_private.attendance_receipts', SQL)

    def test_fingerprint_matches_fixed_contract(self):
        digest = framed_digest('attendance-status-v1', 'ee000000-0000-4000-8000-000000000001')
        self.assertEqual(digest, 'f7b75d6b40308767906a4a6c306521df01f28d6f9eb3a6b92992d508ce0c3d49')
        operation = framed_digest('attendance-sync-v1', 'bb000000-0000-4000-8000-000000000001',
            'dd000000-0000-4000-8000-000000000001', '2026-11-27', '0', digest)
        self.assertEqual(operation, 'b0653bae852104f3f9ef3a580f7aa7af450d96b494e20582aa4659adc152584f')
        self.assertIn(operation, FIXTURE)
        self.assertIn('pg_catalog.int4send(pg_catalog.octet_length(bytes))', SQL)
        self.assertIn('pg_catalog.sha256(payload)', SQL)
        self.assertNotEqual(framed_digest('a', 'bc'), framed_digest('ab', 'c'))

    def test_authorization_and_replay_order(self):
        self.assertLess(SQL.index('lock table'), SQL.index('select m.role, m.linked_employee_id into actor_role, actor_employee'))
        self.assertLess(SQL.index("actor_role not in ('super_admin','admin','supervisor')"), SQL.index('select r.* into receipt'))
        self.assertIn('m.user_id = p_actor and m.active and o.active', SQL)
        self.assertIn('receipt.actor_user_id <> p_actor', SQL)
        self.assertLess(SQL.index('return receipt;'), SQL.index('insert into public.at_attendance'))

    def test_fail_closed_on_policy_and_revision(self):
        for condition in ("'asia/aden'", 'p_date < today - 9 or p_date > today', "m.state = 'open'", 'public.at_employee_history', 'public.at_status_history', "s.code_key in ('present','absent')", 'p_date between g.start_date and g.end_date', 'coalesce(prior_revision, 0) <> p_expected', 'revision = p_expected;'):
            self.assertIn(condition, SQL)
        self.assertIn('in share mode nowait;', SQL)
        self.assertIn('in share row exclusive mode nowait;', SQL)
        self.assertIn("current_setting('transaction_isolation') <> 'read committed'", SQL)

    def test_atomic_write_and_negative_fixtures(self):
        self.assertTrue(SQL.strip().endswith('commit;'))
        self.assertTrue(FIXTURE.strip().endswith('rollback;'))
        self.assertLess(SQL.index('insert into public.at_attendance'), SQL.index('insert into public.at_audit_logs'))
        self.assertLess(SQL.index('insert into public.at_audit_logs'), SQL.index('insert into at_private.attendance_receipts'))
        for case in ('disabled actor accepted','out of scope supervisor write accepted','cross tenant accepted','forged operation accepted','replay duplicated audit','stale revision accepted','locked month accepted','grant overwritten','future date accepted','partial write survived rollback','old receipt rewound state','receipt deleted','pilot exposed to api role'):
            self.assertIn(case, FIXTURE)

    def test_supervisor_scope_checked_before_receipt_replay(self):
        self.assertIn('public.at_employee_history, public.at_supervisor_scope,', SQL)
        for condition in ('e.organization_id = p_org', 'e.id = actor_employee and e.active',
                          's.organization_id = p_org', 's.user_id = p_actor and s.employee_id = p_employee'):
            self.assertIn(condition, SQL)
        self.assertLess(SQL.index('supervisor scope not authorized'), SQL.index('select r.* into receipt'))
        self.assertIn("actor_role = 'supervisor' and p_date <> today", SQL)
        self.assertLess(SQL.index('supervisor correction requires review'), SQL.index('insert into public.at_attendance'))
        for case in ('incorrect supervisor receipt', 'supervisor replay duplicated audit', 'revoked scope replay accepted',
                     'inactive linked employee replay accepted', 'supervisor past write accepted'):
            self.assertIn(case, FIXTURE)

    def test_no_android_wiring(self):
        app = ROOT / 'app/src/main'
        self.assertNotIn('android.permission.INTERNET', (app / 'AndroidManifest.xml').read_text())
        for file in app.rglob('*.kt'):
            self.assertNotIn('apply_attendance_sync', file.read_text())


if __name__ == '__main__':
    unittest.main()
