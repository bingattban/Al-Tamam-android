import pathlib
import re
import sqlite3
from contextlib import closing
import unittest

ROOT = pathlib.Path(__file__).resolve().parents[1]
SQL = (ROOT / 'server/schema_grant_sync.sql').read_text().lower()
FIXTURE = (ROOT / 'server/test_schema_grant_sync.sql').read_text().lower()


def register_grant_audit_query(db):
    """Execute the actual SQL function body through SQLite (not PostgreSQL RLS/locks)."""
    body = SQL.split('create function at_private.has_grant_member_audit(',1)[1].split('as $$',1)[1].split('$$;',1)[0]
    body = body.replace('public.', '').replace('at_private.', '')
    for name in ('p_org','p_grant','p_employee'):
        body = body.replace(name, ':'+name)
    db.executescript("""create table if not exists at_leave_permission_grants(organization_id text,id text,is_frozen int,created_by_user_id text);
        create table if not exists at_leave_permission_members(organization_id text,grant_id text,employee_id text);
        create table if not exists grant_receipts(organization_id text,grant_id text);
        create table if not exists grant_receipt_members(organization_id text,grant_id text,employee_id text,audit_id text);
        create table if not exists at_audit_logs(organization_id text,id text,actor_user_id text,target_employee_id text,action_name text);""")
    db.create_function('has_grant_member_audit',3,lambda o,g,e: db.execute(body,dict(p_org=o,p_grant=g,p_employee=e)).fetchone()[0])


class CloudGrantSyncContract(unittest.TestCase):
    def test_private_and_atomic(self):
        self.assertTrue(SQL.strip().endswith('commit;'))
        self.assertIn("security invoker set search_path = ''", SQL)
        self.assertNotRegex(SQL, r'(?m)^grant\s|security\s+definer')
        self.assertIn('alter table at_private.grant_receipts enable row level security', SQL)
        self.assertIn('revoke all on table at_private.grant_receipts from public, anon, authenticated, service_role', SQL)
        self.assertIn('from public, anon, authenticated, service_role;\ncommit;', SQL)

    def test_authorization_precedes_replay(self):
        self.assertLess(SQL.index("m.role in ('super_admin','admin')"), SQL.index('select g.* into old_grant'))
        self.assertIn('m.active and o.active', SQL)
        self.assertIn('old_grant.created_by_user_id is distinct from p_actor', SQL)
        self.assertIn('actual_ids is distinct from member_ids', SQL)
        self.assertIn('not exists (select 1 from at_private.grant_receipts', SQL)

    def test_period_and_members(self):
        for check in ('p_start < today', "m.state = 'open'", "'asia/aden'", 'e.joined_date <= p_start',
                      'e.removed_date > p_end', 'public.at_employee_history', 'e.shift_id = p_shift and e.active',
                      'cardinality(member_ids) is distinct from cardinality(p_members)', 'day_count > 366'):
            self.assertIn(check, SQL)

    def test_no_overwrite_or_overlap(self):
        self.assertIn('g.start_date <= p_end and g.end_date >= p_start', SQL)
        self.assertIn('a.official_date between p_start and p_end', SQL)
        self.assertIn('in share row exclusive mode nowait', SQL)
        self.assertNotIn('update public.at_attendance', SQL)
        self.assertNotIn('delete from public.at_attendance', SQL)

    def test_write_order_and_receipt(self):
        stages = ['insert into public.at_leave_permission_grants', 'insert into public.at_leave_permission_members',
                  'insert into public.at_attendance', 'update public.at_leave_permission_grants',
                  'insert into at_private.grant_receipts', 'insert into public.at_audit_logs',
                  'insert into at_private.grant_receipt_members']
        positions = [SQL.index(s) for s in stages]
        self.assertEqual(positions, sorted(positions))
        self.assertIn('before update or delete on at_private.grant_receipts', SQL)

    def test_grant_audit_composite_constraints(self):
        # Execute the real link table definition using SQLite-compatible type names.
        ddl = re.search(r'create table at_private\.grant_receipt_members \(.*?\n\);', SQL, re.S).group()
        ddl = ddl.replace('at_private.', '').replace('public.', '')
        with closing(sqlite3.connect(':memory:')) as db:
            db.execute('pragma foreign_keys=on')
            db.executescript("""
                create table grant_receipts(organization_id text, grant_id text, primary key(organization_id,grant_id));
                create table at_leave_permission_members(organization_id text, grant_id text, employee_id text, primary key(organization_id,grant_id,employee_id));
                create table at_audit_logs(organization_id text,id text,primary key(organization_id,id));
            """)
            db.execute(ddl)
            db.executemany('insert into grant_receipts values(?,?)', [('o','g'),('o','g2'),('x','g')])
            db.executemany('insert into at_leave_permission_members values(?,?,?)', [('o','g','e1'),('o','g','e2'),('o','g2','e1'),('x','g','e1'),('o','missing','e1')])
            db.executemany('insert into at_audit_logs values(?,?)', [('o','a1'),('o','a2'),('x','a3')])
            db.execute("insert into grant_receipt_members values('o','g','e1','a1')")
            for row in [('o','g','e2','a1'),('o','g','e1','a2'),('o','g','e3','a2'),('o','g','e2','a3'),('o','missing','e1','a2'),('o','g2','e1','a1'),('x','g','e1','a2')]:
                with self.subTest(row=row), self.assertRaises(sqlite3.IntegrityError):
                    db.execute('insert into grant_receipt_members values(?,?,?,?)', row)
            db.execute("insert into grant_receipt_members values('o','g','e2','a2')")
            with self.assertRaises(sqlite3.IntegrityError):
                db.execute("delete from at_audit_logs where organization_id='o' and id='a1'")
            self.assertEqual(db.execute('select count(*) from grant_receipt_members').fetchone(), (2,))

    def test_historical_grant_member_audit(self):
        with closing(sqlite3.connect(':memory:')) as db:
            register_grant_audit_query(db)
            def valid(o='o',g='g',e='e'):
                return bool(db.execute('select has_grant_member_audit(?,?,?)',(o,g,e)).fetchone()[0])
            self.assertFalse(valid())
            db.execute("insert into at_leave_permission_grants values('o','g',1,'u')")
            db.execute("insert into at_leave_permission_members values('o','g','e')")
            self.assertFalse(valid())
            db.execute("insert into grant_receipts values('o','g')")
            db.execute("insert into grant_receipt_members values('o','g','e','a')")
            self.assertFalse(valid())
            db.execute("insert into at_audit_logs values('o','a','u','e','grant_sync')")
            self.assertTrue(valid())
            for table,field,bad,good in [
                ('at_leave_permission_grants','is_frozen',0,1),
                ('at_leave_permission_grants','created_by_user_id','other','u'),
                ('at_leave_permission_members','employee_id','other','e'),
                ('grant_receipts','organization_id','other','o'),
                ('grant_receipt_members','grant_id','other','g'),
                ('grant_receipt_members','audit_id','other','a'),
                ('at_audit_logs','organization_id','other','o'),
                ('at_audit_logs','actor_user_id',None,'u'),
                ('at_audit_logs','target_employee_id','other','e'),
                ('at_audit_logs','action_name','other','grant_sync')]:
                with self.subTest(table=table,field=field):
                    db.execute(f'update {table} set {field}=?',(bad,)); self.assertFalse(valid())
                    db.execute(f'update {table} set {field}=?',(good,)); self.assertTrue(valid())
            self.assertFalse(valid('other')); self.assertFalse(valid(e='other')); self.assertFalse(valid(g='other'))
        for name,count in [('rollover_sync',5),('correction_sync',1),('pending_resolution',2)]:
            source=(ROOT/f'server/schema_{name}.sql').read_text()
            self.assertEqual(source.count('at_private.has_grant_member_audit('),count)
            self.assertIn('at_private.grant_receipts, at_private.grant_receipt_members in share mode nowait',source)
        self.assertIn('revoke all on function at_private.has_grant_member_audit(uuid,uuid,uuid) from public,anon,authenticated,service_role',SQL)

    def test_fixture_and_no_wiring(self):
        self.assertTrue(FIXTURE.strip().endswith('rollback;'))
        for case in ('disabled grant actor accepted', 'incomplete shift roster accepted', 'changed replay accepted',
                     'inclusive overlap accepted', 'existing attendance overwritten', 'locked month accepted',
                     'rejected grant partially persisted', 'grant function exposed'):
            self.assertIn(case, FIXTURE)
        app = ROOT / 'app/src/main'
        self.assertNotIn('android.permission.INTERNET', (app / 'AndroidManifest.xml').read_text())
        for path in app.rglob('*.kt'):
            self.assertNotIn('apply_grant_sync', path.read_text())


if __name__ == '__main__':
    unittest.main()
