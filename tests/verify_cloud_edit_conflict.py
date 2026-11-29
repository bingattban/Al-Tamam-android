from pathlib import Path
import unittest
import sqlite3
from contextlib import closing

ROOT = Path(__file__).resolve().parents[1]
SQL = (ROOT/'server/schema_edit_conflict.sql').read_text().lower()
FIXTURE = (ROOT/'server/test_schema_edit_conflict.sql').read_text().lower()

class CloudEditConflictChecks(unittest.TestCase):
    def test_private_boundary(self):
        self.assertEqual(SQL.count('create function at_private.'), 10)
        self.assertEqual(SQL.count('revoke all on function at_private.'), 11)
        self.assertNotIn('security definer', SQL)
        self.assertNotIn('grant execute', SQL)
        self.assertEqual(SQL.count('enable row level security'),2)
    def test_final_schema_retires_legacy_dispatch(self):
        body = SQL.split('create or replace function at_private.dispatch_attendance(', 1)[1].split('end; $$;', 1)[0]
        executable = body.split('\nbegin\n', 1)[1].strip()
        self.assertEqual(executable, "raise exception 'ordinary attendance requires an edit ticket' using errcode='42501';")
        self.assertIn("security invoker set search_path = ''", body)
        self.assertIn('revoke all on function at_private.dispatch_attendance(uuid,jsonb,text,uuid,date,uuid,bigint,text) from public,anon,authenticated,service_role;', SQL)
        self.assertGreater(SQL.index('create or replace function at_private.dispatch_attendance('), SQL.index('create function at_private.submit_attendance_edit('))
        self.assertTrue(SQL.strip().endswith('commit;'))
        for label in ('legacy dispatch accepted', 'retired dispatch mutated data', 'client attendance function executable', 'legacy overwrite accepted', 'legacy overwrite mutated history'):
            self.assertIn(label, FIXTURE)
        self.assertIn('array[claims,admin_claims,supervisor_claims]', FIXTURE)
        self.assertIn('at_private.apply_attendance_sync', SQL.split('create function at_private.submit_attendance_edit(',1)[1].split('end; $$;',1)[0])

    def test_ticket_and_exact_confirmation(self):
        for text in ('e.actor_user_id=actor and e.session_id=sid', 'at_private.require_fresh_edit_ticket(t.expires_at,t.official_date)',
                     'p_confirm_revision=rev', 't.reviewed_revision is not distinct from rev',
                     't.reviewed_status is not distinct from p_status', 'at_private.apply_attendance_sync',
                     'for update nowait', 'committed_operation=op'):
            self.assertIn(text,SQL)
    def test_mode_stays_disconnected(self):
        config=(ROOT/'app/src/main/java/com/altamam/app/security/CloudProvisioningPolicy.kt').read_text()
        self.assertIn('DATA_SOURCE_MODE = "LOCAL_SQLITE"',config)
        self.assertNotIn('android.permission.INTERNET',(ROOT/'app/src/main/AndroidManifest.xml').read_text())
    def test_fixture_coverage(self):
        for term in ('incorrect role matrix','admin override failed','duplicate commit','stale confirmation accepted',
                     'supervisor overwrite accepted','foreign ticket accepted','revoked session accepted',
                     'ambiguous provenance allowed','ambiguous confirmation accepted'):
            self.assertIn(term,FIXTURE)
        self.assertTrue(FIXTURE.strip().endswith('rollback;'))

    def test_provenance_query_fails_closed(self):
        # Exercise the actual aggregate query with SQLite-compatible syntax.
        # This does not replace the PostgreSQL transaction fixture.
        query = SQL.split('select count(*),max(case when x.status_id=status', 1)[1].split(';', 1)[0]
        query = 'select count(*),max(case when x.status_id=status' + query
        query = query.replace('into provenance_count,previous_role', '').replace('at_private.', '').replace('public.', '')
        for old, new in [('x.status_id=status', 'x.status_id=:status'), ('=p_org', '=:org'),
                         ('=t.employee_id', '=:employee'), ('=t.official_date', '=:day'), ('=rev', '=:rev')]:
            query = query.replace(old, new)
        self.assertIn('if provenance_count<>1 then previous_role:=null; end if;', SQL)
        with closing(sqlite3.connect(':memory:')) as db:
            db.executescript("""
                create table attendance_receipts(organization_id text,operation_id text,employee_id text,official_date text,revision int,status_id text,actor_user_id text,audit_id text);
                create table at_audit_logs(organization_id text,id text,actor_user_id text,target_employee_id text,action_name text);
                create table attendance_edit_roles(organization_id text,operation_id text,actor_role text,primary key(organization_id,operation_id));
            """)
            def resolved(rows):
                db.execute('delete from attendance_receipts')
                db.execute('delete from attendance_edit_roles')
                db.execute('delete from at_audit_logs')
                for org, op, employee, day, rev, status, role in rows:
                    db.execute('insert into attendance_receipts values(?,?,?,?,?,?,?,?)', (org,op,employee,day,rev,status,'actor',op))
                    db.execute('insert into at_audit_logs values(?,?,?,?,?)',(org,op,'actor',employee,'attendance_sync' if op != 'bad' else 'wrong'))
                    if role is not None:
                        db.execute('insert into attendance_edit_roles values(?,?,?)',(org,op,role))
                count, role = db.execute(query,dict(org='A',employee='E',day='D',rev=4,status='present')).fetchone()
                return role if count == 1 else None
            base = ('A','1','E','D',4,'present','supervisor')
            cases = [([],None), ([('A','bad','E','D',4,'present','supervisor')],None), ([base],'supervisor'), ([base[:-1]+(None,)],None),
                     ([base[:5]+('absent','admin')],None),
                     ([base,('A','2','E','D',4,'present','admin')],None),
                     ([base,('A','2','E','D',4,'absent','admin')],None),
                     ([base,('A','2','E','D',4,'present',None)],None),
                     ([base,('B','2','E','D',4,'present','admin')],'supervisor'),
                     ([base,('A','2','E','D',3,'present','admin')],'supervisor'),
                     ([base,('A','2','X','D',4,'present','admin')],'supervisor'),
                     ([base,('A','2','E','Y',4,'present','admin')],'supervisor')]
            for rows, expected in cases:
                with self.subTest(rows=rows):
                    self.assertEqual(resolved(rows), expected)

    def test_ticket_freshness_at_every_return(self):
        helper = SQL.split('create function at_private.require_fresh_edit_ticket(', 1)[1].split('end; $$;', 1)[0]
        self.assertIn('checked_at timestamptz := pg_catalog.clock_timestamp()', helper)
        self.assertIn('p_expires is null or p_expires<=checked_at', helper)
        self.assertIn("p_day is distinct from (checked_at at time zone 'asia/aden')::date", helper)
        begin = SQL.split('create function at_private.begin_attendance_edit(', 1)[1].split('end; $$;', 1)[0]
        self.assertIn('returning id,expires_at into ticket,expiry', begin)
        self.assertIn('perform at_private.require_fresh_edit_ticket(expiry,p_day);\n    return', begin)
        submit = SQL.split('create function at_private.submit_attendance_edit(', 1)[1].split('end; $$;', 1)[0]
        self.assertEqual(submit.count('perform at_private.require_fresh_edit_ticket(t.expires_at,t.official_date);'), 4)
        self.assertEqual(submit.count('return pg_catalog.jsonb_build_object'), 3)
        for line in submit.splitlines():
            if 'return pg_catalog.jsonb_build_object' in line:
                guard = line[:len(line)-len(line.lstrip())] + 'perform at_private.require_fresh_edit_ticket(t.expires_at,t.official_date);'
                self.assertIn(guard+'\n'+line, submit)
        self.assertLess(submit.index('committed_operation=op'), submit.rindex('require_fresh_edit_ticket'))
        for label in ('expired uncommitted ticket accepted', 'expired committed ticket accepted',
                      'expiry boundary accepted', 'previous official day accepted', 'invalid ticket changed attendance'):
            self.assertIn(label, FIXTURE)

    def test_replay_receipt_identity(self):
        replay = SQL.split('if t.committed_operation is not null then', 1)[1].split("return pg_catalog.jsonb_build_object", 1)[0]
        condition = replay.split('if r.actor_user_id', 1)[1].split(' then', 1)[0]
        condition = 'r.actor_user_id' + condition
        for field, parameter in [('r.actor_user_id', ':receipt_actor'), ('actor', ':actor'),
                                 ('r.employee_id', ':receipt_employee'), ('t.employee_id', ':employee'),
                                 ('r.official_date', ':receipt_day'), ('t.official_date', ':day'),
                                 ('r.status_id', ':receipt_status'), ('p_status', ':status'),
                                 ('r.expected_revision', ':receipt_revision'), ('t.base_revision', ':base_revision')]:
            import re
            condition = re.sub(r'(?<![\w:])'+re.escape(field)+r'(?!\w)', parameter, condition)
        valid = dict(receipt_actor='A', actor='A', receipt_employee='E', employee='E', receipt_day='D', day='D',
                     receipt_status='P', status='P', receipt_revision=4, base_revision=3)
        cases = [({}, 0), ({'receipt_actor':'B'}, 1), ({'receipt_employee':'X'}, 1),
                 ({'receipt_day':'Y'}, 1), ({'receipt_status':'A'}, 1), ({'receipt_revision':2}, 1),
                 ({'receipt_revision':3}, 0), ({'receipt_actor':None}, 1)]
        with closing(sqlite3.connect(':memory:')) as db:
            for updates, expected in cases:
                with self.subTest(updates=updates):
                    self.assertEqual(db.execute('select '+condition, valid | updates).fetchone()[0], expected)
        self.assertIn('foreign receipt replay accepted', FIXTURE)

    def test_cleanup_private_and_bounded(self):
        body = SQL.split('create function at_private.prune_expired_edit_tickets(',1)[1].split('end; $$;',1)[0]
        for token in ('security invoker set search_path', 'p_org is null', 'p_limit is null',
                      'p_limit not between 1 and 1000', 'clock_timestamp()', 'row exclusive mode nowait',
                      'order by e.expires_at,e.id limit p_limit for update of e skip locked',
                      'get diagnostics removed = row_count'):
            self.assertIn(token,body)
        self.assertEqual(body.count('delete from '),1)
        self.assertIn('delete from at_private.attendance_edit_tickets',body)
        self.assertNotIn('attendance_receipts',body)
        self.assertNotIn('at_audit_logs',body)
        self.assertIn('revoke all on function at_private.prune_expired_edit_tickets(uuid,integer) from public,anon,authenticated,service_role',SQL)
        for label in ('bounded cleanup failed','oldest cleanup order failed','cleanup retry failed',
                      'cleanup removed foreign or active ticket','cleanup changed permanent history',
                      'pruned ticket accepted','invalid cleanup limit accepted','missing cleanup scope accepted'):
            self.assertIn(label,FIXTURE)

    def test_cleanup_selection_and_history(self):
        # Execute the actual candidate predicate and deletion in SQLite; row locks
        # and PL/pgSQL still require the PostgreSQL fixture.
        body = SQL.split('with expired as (',1)[1].split('get diagnostics',1)[0]
        candidates = body.split('for update of e skip locked',1)[0].strip()
        candidates = candidates.replace('at_private.','').replace('=p_org','=:org').replace('<=cutoff','<=:cutoff').replace('limit p_limit','limit :limit')
        delete = body.split('delete from ',1)[1].split(';',1)[0]
        delete = delete.replace('at_private.','').replace(' using expired x','').replace('t.id=x.id','t.id in (select id from expired)').replace('=p_org','=:org').replace('<=cutoff','<=:cutoff')
        delete = 'with expired as ('+candidates+') delete from '+delete.replace('attendance_edit_tickets t','attendance_edit_tickets as t')
        with closing(sqlite3.connect(':memory:')) as db:
            db.executescript("""
                pragma foreign_keys=on;
                create table receipts(id text primary key);
                create table audit(id text primary key);
                create table attendance_edit_tickets(id text primary key, organization_id text, expires_at int, committed_operation text references receipts(id));
                create index at_edit_tickets_expiry on attendance_edit_tickets(organization_id,expires_at,id);
                insert into receipts values('r'); insert into audit values('a');
                insert into attendance_edit_tickets values('b','A',5,'r'),('a','A',5,null),('c','A',10,null),('d','A',11,null),('e','B',1,null);
            """)
            args=dict(org='A',cutoff=10,limit=1)
            self.assertEqual(db.execute(candidates,args).fetchall(),[('a',)])
            self.assertTrue(any('at_edit_tickets_expiry' in row[-1] for row in db.execute('explain query plan '+candidates,args)))
            db.execute(delete,args)
            self.assertEqual(db.execute(candidates,args).fetchall(),[('b',)])
            db.execute(delete,args|{'limit':1000})
            self.assertEqual(db.execute('select id from attendance_edit_tickets order by id').fetchall(),[('d',),('e',)])
            db.execute(delete,args|{'limit':1000})
            self.assertEqual(db.execute('select id from attendance_edit_tickets order by id').fetchall(),[('d',),('e',)])
            self.assertEqual(db.execute('select * from receipts').fetchall(),[('r',)])
            self.assertEqual(db.execute('select * from audit').fetchall(),[('a',)])
