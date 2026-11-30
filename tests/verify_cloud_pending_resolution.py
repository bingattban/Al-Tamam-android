"""Structural regression guards, not a substitute for PostgreSQL fixtures."""
import unittest
import sqlite3
import re
from verify_cloud_grant_sync import register_grant_audit_query
from contextlib import closing
from pathlib import Path
ROOT = Path(__file__).resolve().parents[1]
SQL = (ROOT/'server/schema_pending_resolution.sql').read_text().lower()
FIXTURE = (ROOT/'server/test_schema_pending_resolution.sql').read_text().lower()

class PendingResolutionContract(unittest.TestCase):
    def test_private_authorization(self):
        for token in ('security invoker set search_path', 'enable row level security', 'from public,anon,authenticated,service_role',
                      "m.role in ('super_admin','admin')", 'm.active and o.active'):
            self.assertIn(token, SQL)
        self.assertLess(SQL.index('pending resolution not authorized'), SQL.index('select r.* into receipt'))
        self.assertNotIn('security definer', SQL)

    def test_window_and_history(self):
        for token in ('p_first not between p_reviewed_today-9 and p_through', 'p_through>p_reviewed_today', 'today<>p_reviewed_today',
                      "actual_state not in ('open','prelim_closed')", 'actual_state is distinct from expected_state',
                      'pending historical identity not confirmed', 'pending day covered by grant', 'employee not eligible', "'asia/aden'"):
            self.assertIn(token, SQL)

    def test_chain_and_protected_boundary(self):
        for token in ('g.is_frozen and g.end_date<p_first', 'pending origin predecessor mismatch', 'pending predecessor not proven',
                      'r.previous_revision=prior.revision', 'r.grant_id=p_origin', 'day_record.revision<>1', 'pending chain changed or incomplete',
                      'a.revision=p_boundary_revision', 'pending boundary not confirmed', 'at_private.attendance_receipts', 'at_private.correction_receipts'):
            self.assertIn(token, SQL)
        self.assertLess(SQL.index('pending chain changed or incomplete'), SQL.index('update public.at_attendance'))

    def test_historical_origin_and_boundary_counts(self):
        # Run exact SQL count predicates with integer dates; PostgreSQL locking is separate.
        rollover = (ROOT/'server/schema_rollover_sync.sql').read_text().lower()
        queries = []
        for source, pattern, date_expression in (
            (SQL, r"if \((select count\(\*\) from public\.at_leave_permission_members m join public\.at_leave_permission_grants g.*?origin\.end_date between g\.start_date and g\.end_date)\)<>1 then", 'origin.end_date'),
            (rollover, r"select count\(\*\) into grant_count (from public\.at_leave_permission_members m join public\.at_leave_permission_grants g[^;]*?selected_grant\.end_date between g\.start_date and g\.end_date);", 'selected_grant.end_date'),
        ):
            found = re.search(pattern, source, re.S)
            self.assertIsNotNone(found)
            query = found.group(1)
            # The second expression starts after INTO, so restore SELECT.
            if query.startswith('from '):
                query = 'select count(*) ' + query
            queries.append(query.replace('public.', '').replace('p_org', ':org').replace('p_employee', ':employee').replace(date_expression, ':day'))
        for source, suffix in ((SQL, '<=1'), (rollover, '=1')):
            match = re.search(r'\((select count\(\*\) from public\.at_leave_permission_members cm.*?a\.official_date between cg\.start_date and cg\.end_date)\)' + re.escape(suffix), source, re.S)
            self.assertIsNotNone(match)
            queries.append(match.group(1).replace('public.', '').replace('p_org', ':org').replace('p_employee', ':employee').replace('a.organization_id', ':org').replace('a.employee_id', ':employee').replace('a.official_date', ':day'))
        with closing(sqlite3.connect(':memory:')) as db:
            db.executescript("""create table at_leave_permission_grants(organization_id text,id text,start_date int,end_date int,is_frozen int);
                create table at_leave_permission_members(organization_id text,grant_id text,employee_id text);""")
            def add(org, key, employee, start, end, frozen):
                db.execute('insert into at_leave_permission_grants values(?,?,?,?,?)', (org,key,start,end,frozen))
                db.execute('insert into at_leave_permission_members values(?,?,?)', (org,key,employee))
            def assert_count(expected):
                for query in queries:
                    self.assertEqual(db.execute(query, dict(org='a', employee='e', day=10)).fetchone()[0], expected)
            assert_count(0)
            add('a','origin','e',8,10,1)
            assert_count(1)
            add('b','origin','e',8,10,1)
            add('a','other','x',8,10,1)
            add('a','past','e',7,9,1)
            add('a','future','e',11,12,1)
            assert_count(1)
            add('a','overlap','e',10,12,0)
            assert_count(2)
            db.execute("update at_leave_permission_grants set is_frozen=1 where id='overlap'")
            assert_count(2)
        self.assertIn('ambiguous pending origin accepted', FIXTURE)
        self.assertIn('ambiguous pending boundary accepted', FIXTURE)
        self.assertIn('pending historical grant inconsistent', rollover)
        self.assertIn('g.grant_type=prior_origin.pending_origin_type', rollover)
        self.assertIn('g.end_date<p_date-1', rollover)
        self.assertIn('ambiguous historical pending grant accepted', (ROOT/'server/test_schema_rollover_sync.sql').read_text())

    def test_pending_provenance_requires_matching_audit(self):
        # Execute the two actual predicates, with PostgreSQL dates represented as integers.
        queries = re.findall(r"not exists\((select 1 from at_private\.rollover_provenance r.*?l\.actor_user_id is not null\))\)", SQL, re.S)
        self.assertEqual(len(queries), 2)
        with closing(sqlite3.connect(':memory:')) as db:
            db.executescript("""create table rollover_provenance(organization_id text,employee_id text,official_date int,
                revision int,status_id text,source_type text,grant_id text,pending_origin_type text,previous_revision int,audit_id text);
                create table at_audit_logs(organization_id text,id text,target_employee_id text,action_name text,actor_user_id text);""")
            db.execute("insert into rollover_provenance values('o','e',10,1,'p','smart_pending','g','leave',1,'a')")
            db.execute("insert into at_audit_logs values('o','a','e','rollover_sync','u')")
            params = dict(org='o', employee='e', first=11, day=10, revision=1, pending='p', origin='g', kind='leave')
            mapped = []
            for query in queries:
                query = query.replace('at_private.', '').replace('public.', '')
                for old,new in [('p_first-1',':first-1'),('day_record.revision',':revision'),('prior.revision',':revision'),
                                ('origin.grant_type',':kind'),('p_org',':org'),('p_employee',':employee'),
                                ('p_pending',':pending'),('p_origin',':origin'),('r.official_date=d','r.official_date=:day')]:
                    query = query.replace(old,new)
                mapped.append(query)
            def check(expected):
                for q in mapped:
                    self.assertEqual(db.execute(q,params).fetchone() is not None,expected)
            check(True)
            for field,bad,good in [('organization_id','other','o'),('id','other','a'),('target_employee_id','other','e'),
                                   ('action_name','correction_sync','rollover_sync'),('actor_user_id',None,'u')]:
                with self.subTest(field=field):
                    db.execute(f'update at_audit_logs set {field}=?',(bad,)); check(False)
                    db.execute(f'update at_audit_logs set {field}=?',(good,)); check(True)
            db.execute("update at_audit_logs set actor_user_id='different_admin'"); check(True)
            db.execute('delete from at_audit_logs'); check(False)
        self.assertIn('wrong pending provenance audit accepted', FIXTURE)

    def test_receipt_boundary_audit_integrity(self):
        # Execute the full boundary predicate (not just the added audit checks).
        boundary = SQL.split('if p_through<today and not exists(', 1)[1].split(") then\n        raise exception 'pending boundary not confirmed'", 1)[0]
        query = boundary.replace('public.', '').replace('at_private.', '')
        for old, new in [('p_through', ':through'), ('p_boundary_revision', ':revision'),
                         ('p_employee', ':employee'), ('p_org', ':org')]:
            query = query.replace(old, new)
        args = dict(org='o', employee='e', through=10, revision=2)
        with closing(sqlite3.connect(':memory:')) as db:
            db.executescript("""create table at_attendance(organization_id text,employee_id text,official_date int,revision int,status_id text);
                create table at_leave_permission_grants(organization_id text,id text,start_date int,end_date int,is_frozen int,grant_type text,created_by_user_id text);
                create table at_leave_permission_members(organization_id text,grant_id text,employee_id text);
                create table at_statuses(organization_id text,id text,code_key text);
                create table attendance_receipts(organization_id text,employee_id text,official_date int,status_id text,revision int,actor_user_id text,audit_id text);
                create table correction_receipts(organization_id text,employee_id text,official_date int,new_status_id text,revision int,actor_user_id text,audit_id text,exceptional int);
                create table pending_resolution_receipts(organization_id text,employee_id text,first_date int,new_status_id text,actor_user_id text,audit_id text);
                create table at_audit_logs(organization_id text,id text,actor_user_id text,target_employee_id text,action_name text);
                insert into at_attendance values('o','e',11,2,'a');
                insert into at_statuses values('o','a','absent');""")
            register_grant_audit_query(db)
            def accepted(expected):
                self.assertEqual(db.execute(query,args).fetchone() is not None,expected)
            accepted(False)
            for table, action, row in (
                ('correction_receipts','correction_sync',('o','e',11,'a',2,'u','audit',0)),
                ('correction_receipts','exceptional_correction_sync',('o','e',11,'a',2,'u','audit',1)),
                ('pending_resolution_receipts','pending_resolution_sync',('o','e',11,'a','u','audit')),
            ):
                with self.subTest(action=action):
                    db.execute(f'insert into {table} values({",".join("?" for _ in row)})',row)
                    accepted(False)
                    db.execute('insert into at_audit_logs values(?,?,?,?,?)',('o','audit','u','e',action))
                    accepted(True)
                    for field,bad,good in [('organization_id','other','o'),('id','other','audit'),
                        ('actor_user_id','other','u'),('actor_user_id',None,'u'),('target_employee_id','other','e'),
                        ('action_name','wrong',action)]:
                        db.execute(f'update at_audit_logs set {field}=?',(bad,)); accepted(False)
                        db.execute(f'update at_audit_logs set {field}=?',(good,)); accepted(True)
                    db.execute("update at_attendance set revision=3"); accepted(False)
                    db.execute("update at_attendance set revision=2,status_id='p'"); accepted(False)
                    db.execute("update at_attendance set status_id='a'"); accepted(True)
                    db.execute(f'delete from {table}'); db.execute('delete from at_audit_logs')
            # Ordinary attendance now also requires matching audit evidence.
            db.execute("insert into attendance_receipts values('o','e',11,'a',2,'u','audit')"); accepted(False)
            db.execute("insert into at_audit_logs values('o','audit','u','e','attendance_sync')"); accepted(True)
            db.execute("update at_audit_logs set target_employee_id='other'"); accepted(False)
            db.execute('delete from attendance_receipts'); db.execute('delete from at_audit_logs'); accepted(False)
            db.execute("update at_attendance set status_id='l'")
            db.execute("insert into at_statuses values('o','l','leave')")
            db.execute("insert into at_leave_permission_grants values('o','g',11,11,1,'leave','u')")
            db.execute("insert into at_leave_permission_members values('o','g','e')"); accepted(False)
            db.execute("insert into grant_receipts values('o','g')")
            db.execute("insert into grant_receipt_members values('o','g','e','ga')")
            db.execute("insert into at_audit_logs values('o','ga','u','e','grant_sync')"); accepted(True)
        self.assertIn('wrong receipt boundary audit accepted', FIXTURE)
        self.assertIn('receipt boundary rewritten', FIXTURE)

    def test_atomic_cas(self):
        for token in ('in share row exclusive mode nowait', 'and status_id=p_pending and revision=1', 'affected<>p_through-p_first+1',
                      'before update or delete on at_private.pending_resolution_receipts', 'foreign key (organization_id,origin_grant_id,employee_id)'):
            self.assertIn(token, SQL)
        self.assertLess(SQL.index('update public.at_attendance'),SQL.index('insert into public.at_audit_logs'))
        self.assertLess(SQL.index('insert into public.at_audit_logs'),SQL.index('insert into at_private.pending_resolution_receipts'))
        self.assertNotIn('update at_private.rollover_provenance', SQL)
        self.assertNotIn('delete from public.at_attendance', SQL)

    def test_replay_request_binding(self):
        for token in ('receipt.actor_user_id<>p_actor','receipt.employee_id<>p_employee','receipt.first_date<>p_first',
                      'receipt.through_date<>p_through','receipt.reviewed_today<>p_reviewed_today','receipt.pending_status_id<>p_pending',
                      'receipt.new_status_id<>p_new','receipt.origin_grant_id<>p_origin','receipt.boundary_revision is distinct from p_boundary_revision',
                      'receipt.reason<>p_reason'):
            self.assertIn(token, SQL)

    def test_fixtures_and_app_isolation(self):
        self.assertTrue(FIXTURE.strip().endswith('rollback;'))
        for token in ('supervisor resolution accepted','wrong origin accepted','automatic boundary accepted','stale pending chain accepted',
                      'pending resolution rollback failed','pending original provenance lost','duplicate pending resolution audit',
                      'changed pending replay accepted','pending receipt mutated','permission resolution failed','stale manual boundary accepted','locked pending month accepted','manual boundary not preserved','disabled actor replay accepted','pending resolution function exposed'):
            self.assertIn(token, FIXTURE)
        app=ROOT/'app/src/main'
        self.assertNotIn('android.permission.INTERNET',(app/'AndroidManifest.xml').read_text())
        for p in app.rglob('*.kt'):
            self.assertNotIn('resolve_pending_sync',p.read_text())

if __name__=='__main__': unittest.main()
