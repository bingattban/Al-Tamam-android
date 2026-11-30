"""Exercise the actual replay predicates on SQLite; PL/pgSQL requires the server fixture."""
from verify_cloud_grant_sync import register_grant_audit_query
import re
import sqlite3
import unittest
from contextlib import closing
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]


class ReceiptReplayIntegrity(unittest.TestCase):
    def check_contract(self, suffix, error, result_name, is_pending):
        sql = (ROOT / f'server/schema_{suffix}.sql').read_text()
        fixture = (ROOT / f'server/test_schema_{suffix}.sql').read_text()
        replay = sql[sql.index('    if found then'):sql.index(f'        return {result_name};')]
        self.assertIn(error, replay)
        self.assertLess(sql.index(error), sql.index('update public.at_attendance'))
        for phrase in ('rewound receipt accepted', 'same revision inconsistent receipt accepted',
                       'replay rewrote later revision'):
            self.assertIn(phrase, fixture)
        attendance = re.search(r'(select (?:count\(\*\)|1) from public\.at_attendance a where .*?)(?:\)<>p_through-p_first\+1|\)\n            or not exists)', replay, re.S)
        audit = re.search(r'(select 1 from public\.at_audit_logs l where .*?)\) then', replay, re.S)
        self.assertIsNotNone(attendance)
        self.assertIsNotNone(audit)
        def bind(query):
            query = query.replace('public.', '')
            for source, target in [('result.revision', 'revision'), ('result.new_status_id', 'new'),
                                   (f'{result_name}.audit_id', 'audit'), ('p_org', 'org'),
                                   ('p_employee', 'employee'), ('p_date', 'day'), ('p_first', 'first'),
                                   ('p_through', 'through'), ('p_new', 'new'), ('p_actor', 'actor'),
                                   ('p_exceptional', 'exceptional')]:
                query = query.replace(source, ':' + target)
            return query
        attendance_query, audit_query = bind(attendance.group(1)), bind(audit.group(1))
        values = dict(org='o', employee='e', actor='u', day=10, first=9, through=10,
                      revision=2, new='present', audit='audit', exceptional=0)
        action = 'pending_resolution_sync' if is_pending else 'correction_sync'
        with closing(sqlite3.connect(':memory:')) as db:
            db.executescript('''create table at_attendance(organization_id text,employee_id text,official_date int,
                revision int,status_id text,primary key(organization_id,employee_id,official_date));
                create table at_audit_logs(organization_id text,id text,actor_user_id text,target_employee_id text,
                action_name text,primary key(organization_id,id));''')
            db.executemany('insert into at_attendance values(?,?,?,?,?)',
                           [('o','e',9,2,'present'), ('o','e',10,2,'present'),
                            ('other','e',10,2,'present'), ('o','other',10,2,'present')])
            db.execute('insert into at_audit_logs values(?,?,?,?,?)', ('o','audit','u','e',action))
            def valid():
                rows = db.execute(attendance_query, values).fetchone()
                attendance_ok = rows == (2 if is_pending else 1,)
                return attendance_ok and db.execute(audit_query, values).fetchone() == (1,)
            self.assertTrue(valid())
            for rev,status,expected in [(1,'present',False),(2,'absent',False),(3,'absent',True),(2,'present',True)]:
                with self.subTest(suffix=suffix, revision=rev, status=status):
                    db.execute('update at_attendance set revision=?,status_id=? where organization_id=\'o\' and employee_id=\'e\' and official_date=10',(rev,status))
                    self.assertEqual(valid(), expected)
            db.execute("delete from at_attendance where organization_id='o' and employee_id='e' and official_date=10")
            self.assertFalse(valid())
            db.execute("insert into at_attendance values('o','e',10,2,'present')")
            if is_pending:
                db.execute("delete from at_attendance where organization_id='o' and employee_id='e' and official_date=9")
                self.assertFalse(valid())
                db.execute("insert into at_attendance values('o','e',9,2,'present')")
            for field,bad,good in [('actor_user_id','other','u'),('target_employee_id','other','e'),
                                   ('action_name','wrong',action),('organization_id','other','o'),('id','other','audit')]:
                with self.subTest(suffix=suffix, audit_field=field):
                    db.execute(f'update at_audit_logs set {field}=?',(bad,))
                    self.assertFalse(valid())
                    db.execute(f'update at_audit_logs set {field}=?',(good,))
                    self.assertTrue(valid())
            if not is_pending:
                values['exceptional'] = 1
                self.assertFalse(valid())
                db.execute("update at_audit_logs set action_name='exceptional_correction_sync'")
                self.assertTrue(valid())

    def test_correction_replay(self):
        self.check_contract('correction_sync', 'correction receipt inconsistent', 'result', False)

    def test_pending_replay(self):
        self.check_contract('pending_resolution', 'pending receipt inconsistent', 'receipt', True)

    def test_ordinary_and_ticket_replay(self):
        for suffix, name, expected_fields in [('sync','attendance', ('receipt.revision','receipt.status_id','p_employee','p_date')),
                                               ('edit_conflict','edit', ('r.revision','r.status_id','t.employee_id','t.official_date'))]:
            with self.subTest(suffix=suffix):
                sql = (ROOT / f'server/schema_{suffix}.sql').read_text()
                fixture = (ROOT / f'server/test_schema_{suffix}.sql').read_text()
                match = re.search(r'if not exists \((select 1 from public\.at_attendance a where .*?)\) then\s+raise exception \''+name+r' receipt inconsistent',sql,re.S)
                self.assertIsNotNone(match)
                query = match.group(1).replace('public.', '').replace('p_org', ':org')
                for original, replacement in zip(expected_fields, ('revision','status','employee','day')):
                    query = query.replace(original, ':'+replacement)
                self.assertIn('inconsistent '+name+' replay accepted',fixture)
                with closing(sqlite3.connect(':memory:')) as db:
                    db.execute('create table at_attendance(organization_id text, employee_id text, official_date int, revision int, status_id text)')
                    db.executemany('insert into at_attendance values(?,?,?,?,?)', [('o','e',10,2,'p'),('other','e',10,2,'p'),('o','other',10,2,'p'),('o','e',11,2,'p')])
                    args = dict(org='o',employee='e',day=10,revision=2,status='p')
                    for revision,status,valid in [(2,'p',True),(2,'a',False),(1,'p',False),(3,'a',True)]:
                        db.execute("update at_attendance set revision=?,status_id=? where organization_id='o' and employee_id='e' and official_date=10",(revision,status))
                        self.assertEqual(db.execute(query,args).fetchone() is not None,valid)
                    db.execute("delete from at_attendance where organization_id='o' and employee_id='e' and official_date=10")
                    self.assertIsNone(db.execute(query,args).fetchone())

    def test_ordinary_and_ticket_audit_replay(self):
        for suffix, alias, name in [('sync','receipt','attendance'),('edit_conflict','r','edit')]:
            sql = (ROOT / f'server/schema_{suffix}.sql').read_text()
            match = re.search(r"if not exists \((select 1 from public\.at_audit_logs l where .*?)\) then\s+raise exception '"+name+r" receipt audit inconsistent",sql,re.S)
            self.assertIsNotNone(match)
            query = match.group(1).replace('public.', '').replace('p_org', ':org')
            for field in ('audit_id','actor_user_id','employee_id'):
                query = query.replace(alias+'.'+field, ':'+field)
            with closing(sqlite3.connect(':memory:')) as db:
                db.execute('create table at_audit_logs(organization_id text,id text,actor_user_id text,target_employee_id text,action_name text)')
                args = dict(org='o',audit_id='a',actor_user_id='u',employee_id='e')
                self.assertIsNone(db.execute(query,args).fetchone())
                db.execute("insert into at_audit_logs values('o','a','u','e','attendance_sync')")
                self.assertEqual(db.execute(query,args).fetchone(),(1,))
                for field,bad,good in [('organization_id','x','o'),('id','x','a'),('actor_user_id','x','u'),('actor_user_id',None,'u'),('target_employee_id','x','e'),('action_name','wrong','attendance_sync')]:
                    db.execute(f'update at_audit_logs set {field}=?',(bad,))
                    self.assertIsNone(db.execute(query,args).fetchone())
                    db.execute(f'update at_audit_logs set {field}=?',(good,))
                    self.assertEqual(db.execute(query,args).fetchone(),(1,))
        sql = (ROOT / 'server/schema_sync.sql').read_text()
        self.assertIn('audit_id uuid not null',sql)
        self.assertIn('unique (organization_id, audit_id)',sql)
        self.assertIn('foreign key (organization_id, audit_id) references public.at_audit_logs(organization_id, id)',sql)
        self.assertIn('returning id into written_audit',sql)
        self.assertIn('digest, written_audit)',sql)

    def test_grant_replay_audit_links(self):
        sql = (ROOT / 'server/schema_grant_sync.sql').read_text()
        match = re.search(r"if \((select count\(\*\) from at_private\.grant_receipt_members rm join public\.at_audit_logs l.*?)\) <> cardinality\(member_ids\)", sql, re.S)
        self.assertIsNotNone(match)
        query = match.group(1).replace('public.', '').replace('at_private.', '').replace('p_org', ':org').replace('p_grant', ':grant').replace('p_actor', ':actor').replace('= any(member_ids)', 'in (:e1,:e2)')
        for token in ('primary key (organization_id, grant_id, employee_id)', 'unique (organization_id, audit_id)',
                      'foreign key (organization_id, grant_id) references at_private.grant_receipts',
                      'foreign key (organization_id, grant_id, employee_id) references public.at_leave_permission_members',
                      'foreign key (organization_id, audit_id) references public.at_audit_logs',
                      'returning organization_id, target_employee_id, id', 'get diagnostics linked_count = row_count',
                      'before update or delete on at_private.grant_receipt_members',
                      'alter table at_private.grant_receipt_members enable row level security',
                      'revoke all on table at_private.grant_receipt_members from public, anon, authenticated, service_role'):
            self.assertIn(token, sql)
        with closing(sqlite3.connect(':memory:')) as db:
            db.executescript('''create table at_audit_logs(organization_id text,id text,actor_user_id text,target_employee_id text,action_name text,primary key(organization_id,id));
                create table grant_receipt_members(organization_id text,grant_id text,employee_id text,audit_id text,primary key(organization_id,grant_id,employee_id),unique(organization_id,audit_id));''')
            db.executemany('insert into at_audit_logs values(?,?,?,?,?)', [('o','a1','u','e1','grant_sync'),('o','a2','u','e2','grant_sync'),('other','a2','u','e2','grant_sync')])
            db.executemany('insert into grant_receipt_members values(?,?,?,?)', [('o','g','e1','a1'),('o','g','e2','a2'),('other','g','e2','a2')])
            args = dict(org='o',grant='g',actor='u',e1='e1',e2='e2')
            def valid():
                return db.execute(query,args).fetchone() == (2,)
            self.assertTrue(valid())
            for field,bad,good in [('actor_user_id','other','u'),('actor_user_id',None,'u'),('target_employee_id','e1','e2'),('action_name','wrong','grant_sync')]:
                db.execute(f"update at_audit_logs set {field}=? where organization_id='o' and id='a2'",(bad,))
                self.assertFalse(valid())
                db.execute(f"update at_audit_logs set {field}=? where organization_id='o' and id='a2'",(good,))
                self.assertTrue(valid())
            db.execute("delete from grant_receipt_members where organization_id='o' and employee_id='e2'")
            self.assertFalse(valid())
            with self.assertRaises(sqlite3.IntegrityError):
                db.execute("insert into grant_receipt_members values('o','g','e2','a1')")

    def test_grant_replay_member_days(self):
        sql = (ROOT / 'server/schema_grant_sync.sql').read_text()
        fixture = (ROOT / 'server/test_schema_grant_sync.sql').read_text()
        match = re.search(r'if \((select count\(\*\) from public\.at_attendance a join public\.at_statuses s.*?)\)\s*<> day_count',sql,re.S)
        self.assertIsNotNone(match)
        query = match.group(1).replace('public.', '').replace('p_org', ':org').replace('any(member_ids)', '(:e1,:e2)').replace('= (:e1,:e2)', 'in (:e1,:e2)').replace('p_start', ':start').replace('p_end', ':end').replace('p_type', ':type')
        for case in ('missing grant day accepted','inconsistent grant replay accepted','grant replay rewrote later revision'):
            self.assertIn(case,fixture)
        with closing(sqlite3.connect(':memory:')) as db:
            db.executescript('''create table at_attendance(organization_id text, employee_id text, official_date int, revision int, status_id text, primary key(organization_id,employee_id,official_date));
                create table at_statuses(organization_id text,id text,code_key text,primary key(organization_id,id));''')
            db.executemany('insert into at_statuses values(?,?,?)',[('o','l','leave'),('o','p','permission'),('other','l','leave')])
            db.executemany('insert into at_attendance values(?,?,?,?,?)', [('o',e,d,1,'l') for e in ('a','b') for d in (10,11)] + [('other','b',11,1,'l'),('o','other',11,1,'l'),('o','b',12,1,'l')])
            args = dict(org='o',e1='a',e2='b',start=10,end=11,type='leave')
            def valid():
                return db.execute(query,args).fetchone() == (4,)
            self.assertTrue(valid())
            for revision,status,expected in [(1,'p',False),(2,'p',True),(1,'l',True)]:
                db.execute("update at_attendance set revision=?,status_id=? where organization_id='o' and employee_id='b' and official_date=11",(revision,status))
                self.assertEqual(valid(),expected)
            db.execute("delete from at_attendance where organization_id='o' and employee_id='b' and official_date=11")
            self.assertFalse(valid())


    def test_rollover_replay_and_pending_audit(self):
        sql = (ROOT / 'server/schema_rollover_sync.sql').read_text()
        fixture = (ROOT / 'server/test_schema_rollover_sync.sql').read_text()
        match = re.search(r'if exists \((select 1 from at_private\.rollover_provenance r\s+where r\.organization_id=p_org.*?has_grant_member_audit\(r\.organization_id,r\.grant_id,r\.employee_id\)\)\))\) then', sql, re.S)
        self.assertIsNotNone(match)
        query = match.group(1).replace('public.', '').replace('at_private.', '').replace('p_org', ':org').replace('p_employee', ':employee').replace('p_date', ':day')
        audit = re.search(r'and exists \((select 1 from public\.at_audit_logs l where l\.organization_id=r\.organization_id.*?l\.actor_user_id is not null)\);', sql, re.S)
        self.assertIsNotNone(audit)
        prior_query = 'select 1 from rollover_provenance r where r.organization_id=:org and r.employee_id=:employee and r.official_date=:day and exists (' + audit.group(1).replace('public.', '') + ')'
        for case in ('inconsistent rollover replay accepted','rollover replay rewrote later revision','wrong rollover audit accepted','manual anchor overwritten','wrong predecessor audit accepted'):
            self.assertIn(case, fixture)
        with closing(sqlite3.connect(':memory:')) as db:
            db.executescript('''create table at_attendance(organization_id text,employee_id text,official_date int,revision int,status_id text);
                create table rollover_provenance(organization_id text,employee_id text,official_date int,revision int,status_id text,audit_id text,grant_id text);
                create table at_audit_logs(organization_id text,id text,actor_user_id text,target_employee_id text,action_name text);''')
            db.execute("insert into at_attendance values('o','e',10,1,'p')")
            db.execute("insert into rollover_provenance values('o','e',10,1,'p','a',null)")
            db.execute("insert into at_audit_logs values('o','a','u','e','rollover_sync')")
            register_grant_audit_query(db)
            args = dict(org='o', employee='e', day=10)
            def rejected(): return db.execute(query,args).fetchone() is not None
            def prior_valid(): return db.execute(prior_query,args).fetchone() is not None
            self.assertFalse(rejected()); self.assertTrue(prior_valid())
            for rev,status,expected in [(1,'a',True),(2,'a',False),(1,'p',False)]:
                db.execute('update at_attendance set revision=?,status_id=?',(rev,status))
                self.assertEqual(rejected(),expected)
            for field,bad,good in [('organization_id','other','o'),('id','other','a'),('target_employee_id','other','e'),('action_name','wrong','rollover_sync'),('actor_user_id',None,'u')]:
                with self.subTest(field=field):
                    db.execute(f'update at_audit_logs set {field}=?',(bad,))
                    self.assertTrue(rejected()); self.assertFalse(prior_valid())
                    db.execute(f'update at_audit_logs set {field}=?',(good,))
                    self.assertFalse(rejected()); self.assertTrue(prior_valid())
            db.execute("update rollover_provenance set grant_id='g'")
            self.assertTrue(rejected())
            db.execute("insert into at_leave_permission_grants values('o','g',1,'u')")
            db.execute("insert into at_leave_permission_members values('o','g','e')")
            db.execute("insert into grant_receipts values('o','g')")
            db.execute("insert into grant_receipt_members values('o','g','e','ga')")
            db.execute("insert into at_audit_logs values('o','ga','u','e','grant_sync')")
            self.assertFalse(rejected())
            db.execute("update rollover_provenance set grant_id=null")
            db.execute("delete from at_audit_logs where id='ga'")
            # A different original actor is allowed; replay does not transfer ownership.
            db.execute("update at_audit_logs set actor_user_id='other_actor'")
            self.assertFalse(rejected()); self.assertTrue(prior_valid())
            db.execute('delete from at_audit_logs')
            self.assertTrue(rejected()); self.assertFalse(prior_valid())
            db.execute('delete from rollover_provenance')
            self.assertFalse(rejected()) # manual anchor, not a rollover receipt


if __name__ == '__main__':
    unittest.main()
