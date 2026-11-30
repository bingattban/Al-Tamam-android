from contextlib import closing
import pathlib
import re
import sqlite3
import unittest

ROOT = pathlib.Path(__file__).resolve().parents[1]
SQL = (ROOT / 'server/schema_correction_sync.sql').read_text().lower()
FIXTURE = (ROOT / 'server/test_schema_correction_sync.sql').read_text().lower()

class CorrectionContract(unittest.TestCase):
    def test_private(self):
        self.assertIn("security invoker set search_path = ''", SQL)
        self.assertIn('alter table at_private.correction_receipts enable row level security', SQL)
        self.assertIn('revoke all on table at_private.correction_receipts from public, anon, authenticated, service_role', SQL)
        self.assertTrue(SQL.endswith('from public, anon, authenticated, service_role;\ncommit;\n'))
        self.assertNotIn('security definer', SQL)
        self.assertNotRegex(SQL, r'(?m)^grant\s')

    def test_role_and_idempotency(self):
        self.assertLess(SQL.index("p_exceptional and actor_role <> 'super_admin'"), SQL.index('select r.* into result'))
        for term in ('result.actor_user_id <> p_actor', 'result.reason <> p_reason', 'result.expected_revision <> p_expected',
                     'result.anchor_revision is distinct from p_anchor_revision', 'result.reviewed_today <> p_reviewed_today'):
            self.assertIn(term, SQL)

    def test_month_and_reason(self):
        for term in ('p_date < today - 9', 'p_date > today', 'today - month_end <= 9',
                     "month_state <> 'locked'", "month_state not in ('open','prelim_closed')", 'month_state is distinct from expected_state',
                     'p_reviewed_today <> today', "p_reason !~ '[^[:space:]]'", "'asia/aden'"):
            self.assertIn(term, SQL)
        self.assertNotIn('update public.at_months', SQL)

    def test_protected_anchor(self):
        for term in ('p_date between g.start_date and g.end_date', 'p_date + 1 between g.start_date and g.end_date',
                     'g.is_frozen', 'a.revision = p_anchor_revision', 's.code_key = g.grant_type', 'downstream recalculation requires review'):
            self.assertIn(term, SQL)
        self.assertLess(SQL.index('downstream recalculation requires review'), SQL.index('update public.at_attendance'))

    def test_atomic_compare_and_set(self):
        self.assertIn('in share row exclusive mode nowait', SQL)
        self.assertIn('and revision = p_expected and status_id = p_old', SQL)
        self.assertIn('before update or delete on at_private.correction_receipts', SQL)
        self.assertLess(SQL.index('update public.at_attendance'), SQL.index('insert into public.at_audit_logs'))
        self.assertLess(SQL.index('insert into public.at_audit_logs'), SQL.index('insert into at_private.correction_receipts'))
        self.assertNotIn('delete from public.at_attendance', SQL)

    def test_final_day_guard_on_all_new_mutations(self):
        # Source regression check; real clock/transaction behavior requires PostgreSQL.
        for filename, receipt, result in (
            ('grant_sync', 'grant_receipts', 'p_grant'),
            ('correction_sync', 'correction_receipts', 'result'),
            ('rollover_sync', 'rollover_provenance', 'true'),
            ('pending_resolution', 'pending_resolution_receipts', 'receipt'),
        ):
            with self.subTest(filename=filename):
                sql = (ROOT / f'server/schema_{filename}.sql').read_text().lower()
                guard = r"if \(pg_catalog\.clock_timestamp\(\) at time zone 'asia/aden'\)::date\s*<>\s*today then\s+raise exception 'official day changed' using errcode\s*=\s*'40001';\s*end if;"
                matches = list(re.finditer(guard, sql))
                if filename == 'rollover_sync':
                    self.assertEqual(len(matches), 3)
                    self.assertRegex(sql[matches[0].end():], r'^\s*return false;\s*end if;')
                    self.assertLess(matches[0].end(), sql.index('return false;'))
                    matches = matches[1:]
                else:
                    self.assertEqual(len(matches), 2)
                self.assertLess(matches[0].end(), sql.index('insert into public.at_audit_logs'))
                self.assertGreater(matches[1].start(), sql.index('insert into at_private.' + receipt))
                self.assertRegex(sql[matches[1].end():], r'^\s*return '+result+r';\s*end;')
                # Replay remains a read of an already-committed receipt, not a new mutation.
                if filename != 'rollover_sync':
                    self.assertLess(sql.index('return '+result+';'), matches[0].start())

    def test_unique_correction_anchor_sqlite(self):
        # Exercise the exact count predicate using SQLite-compatible date integers.
        match = re.search(r'elsif p_anchor is null or \((select count\(\*\).*?)\) <> 1 or not exists', SQL, re.S)
        self.assertIsNotNone(match)
        query = match.group(1).replace('public.', '').replace('p_org', ':org').replace('p_employee', ':employee').replace('p_date', ':day')
        with closing(sqlite3.connect(':memory:')) as db:
            db.executescript('''create table at_leave_permission_grants(organization_id text,id text,start_date int,end_date int,is_frozen int);
                create table at_leave_permission_members(organization_id text,grant_id text,employee_id text);''')
            def add(org, key, employee, start, end, frozen=1):
                db.execute('insert into at_leave_permission_grants values(?,?,?,?,?)', (org,key,start,end,frozen))
                db.execute('insert into at_leave_permission_members values(?,?,?)', (org,key,employee))
            def count():
                return db.execute(query, dict(org='a', employee='e', day=10)).fetchone()[0]
            self.assertEqual(count(), 0)
            add('a','anchor','e',11,12)
            self.assertEqual(count(), 1)
            add('b','anchor','e',11,12)
            add('a','other-person','x',11,12)
            add('a','past','e',8,10)
            add('a','future','e',12,13)
            self.assertEqual(count(), 1)
            add('a','overlap','e',10,11,0)
            self.assertEqual(count(), 2)
            db.execute("update at_leave_permission_grants set is_frozen=1 where id='overlap'")
            self.assertEqual(count(), 2)
        self.assertIn('ambiguous correction anchor accepted', FIXTURE)
        self.assertIn('ambiguous correction changed data', FIXTURE)

    def test_fixture_and_isolation(self):
        self.assertTrue(FIXTURE.strip().endswith('rollback;'))
        for term in ('supervisor correction accepted','admin exceptional correction accepted','blank exceptional reason accepted',
                     'ordinary locked correction accepted','unproven downstream accepted','stale anchor accepted','expired preview accepted',
                     'stale correction accepted','correction rollback failed','duplicate correction audit','changed correction replay accepted',
                     'locked month or grant altered','correction receipt mutated','disabled actor replay accepted','correction function exposed'):
            self.assertIn(term, FIXTURE)
        app = ROOT / 'app/src/main'
        self.assertNotIn('android.permission.INTERNET', (app/'AndroidManifest.xml').read_text())
        for path in app.rglob('*.kt'):
            self.assertNotIn('apply_correction_sync',path.read_text())

if __name__ == '__main__':
    unittest.main()
