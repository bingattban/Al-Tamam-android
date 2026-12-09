import json
import pathlib
import sys
import unittest
from uuid import UUID

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parents[1] / 'server'))
import attendance_edit_gateway as g
from fence_gateway import digest

ISSUER = 'https://example.invalid/auth/v1'


def uid(n):
    return str(UUID(int=n))


def request(action='begin'):
    req = dict(protocol=g.PROTOCOL, action=action, request_id=uid(1), session_id=uid(2),
               organization_id=uid(3), actor_user_id=uid(4), employee_id=uid(5),
               official_date='2026-12-09')
    if action == 'submit':
        req.update(ticket_id=uid(6), status_id=uid(7), expected_revision='0',
                   content_digest=digest('attendance-status-v1',uid(7)))
        req['operation_id'] = digest('attendance-sync-v1',req['organization_id'],
            req['employee_id'],req['official_date'],req['expected_revision'],req['content_digest'])
    return req


class DB:
    autocommit = False
    def __init__(self, req, *, fail=None, conflict=False):
        self.req, self.fail, self.conflict = req, fail, conflict
        self.events = []
        self.receipt = {k: req[k] for k in ('organization_id','actor_user_id','employee_id',
            'official_date','operation_id','content_digest','expected_revision')} if req['action']=='submit' else {}
        self.receipt['revision']='1'
    def cursor(self): return self
    def execute(self, sql, args=()):
        self.events.append(sql); self.last = sql
        if self.fail == sql: raise OSError('secret')
    def fetchone(self):
        if self.last == g.DURABILITY_SQL: return (self.fail != 'durability',)
        if self.last in (g.BEGIN_SQL,g.RESTRICTED_BEGIN_SQL): return (dict(ticket_id=uid(6),revision=0,status_id=None),)
        if self.last == g.TICKET_SQL: return (1 if self.fail=='ticket' else 0,)
        if self.last == g.RECEIPT_SQL: return (self.receipt,)
        if self.last == g.RESTRICTED_SUBMIT_SQL:
            return (dict(edit=dict(result='committed',revision=1,status_id=uid(7)),receipt=self.receipt),)
        if self.last == g.SUBMIT_SQL:
            if self.conflict:
                return (dict(result='conflict',ticket_id=uid(6),revision=1,status_id=uid(8),
                    previous_role='supervisor',operation_label='التمام اليومي',can_override=True),)
            return (dict(result='committed',revision=1,status_id=uid(7)),)
        raise AssertionError('unexpected query')
    def close(self): self.events.append('close')
    def commit(self):
        self.events.append('commit')
        if self.fail=='commit': raise OSError('secret')
    def rollback(self): self.events.append('rollback')


class EditGateway(unittest.TestCase):
    def call(self, req, db, *, raw=None, wrong=False, restricted=False):
        return json.loads(g.execute_edit(raw if raw is not None else json.dumps(req).encode(), 'token',
            issuer=ISSUER, verify_jwt=lambda token,issuer: dict(iss=issuer,
                sub=uid(99) if wrong else req['actor_user_id'],session_id=req['session_id'],
                role='authenticated',is_anonymous=False),connect=lambda:db,restricted_execution=restricted))

    def test_begin_commit_and_conflict(self):
        for action, conflict, expected in [('begin',False,'opened'),('submit',False,'committed'),('submit',True,'conflict')]:
            req=request(action); db=DB(req,conflict=conflict)
            reply=self.call(req,db)
            self.assertEqual(reply['result'],expected)
            self.assertTrue(all(reply[k]==v for k,v in req.items()))
            self.assertEqual(db.events[-2:],['commit','close'])
            self.assertEqual(db.events.count('commit'),1)
            self.assertEqual(g.RECEIPT_SQL in db.events,expected=='committed')
            if conflict: self.assertEqual(reply['previous_role'],'supervisor')

    def test_restricted_mode_uses_only_wrappers_and_checks_receipt(self):
        for action in ('begin','submit'):
            req=request(action); db=DB(req)
            self.assertEqual(self.call(req,db,restricted=True)['result'],'opened' if action=='begin' else 'committed')
            self.assertIn(g.RESTRICTED_BEGIN_SQL if action=='begin' else g.RESTRICTED_SUBMIT_SQL,db.events)
            for forbidden in (g.BEGIN_SQL,g.SUBMIT_SQL,g.TICKET_SQL,g.RECEIPT_SQL):
                self.assertNotIn(forbidden,db.events)
        req=request('submit')
        for field in DB(req).receipt:
            db=DB(req); db.receipt[field]='wrong'
            with self.assertRaises(g.EditUnconfirmed): self.call(req,db,restricted=True)
            self.assertNotIn('commit',db.events)
        db=DB(req,fail='commit')
        with self.assertRaises(g.EditUnconfirmed): self.call(req,db,restricted=True)
        self.assertIn('rollback',db.events)
        db=DB(req)
        with self.assertRaises(g.EditUnconfirmed): self.call(req,db,restricted='true')
        self.assertEqual(db.events,[])

    def test_edit_dependencies_match_original_schema_signatures(self):
        from pilot_edit_execution_candidate import DEPENDENCIES, extension_statements, extension_cleanup
        root = pathlib.Path(__file__).resolve().parents[1]
        schema = ''.join((root / 'server' / path).read_text() for path in
                         ('schema_edit_conflict.sql','schema_sync.sql'))
        normalized = ''.join(schema.split())
        self.assertEqual(len(DEPENDENCIES), len(set(DEPENDENCIES)))
        self.assertEqual(len(DEPENDENCIES), 6)
        for signature in DEPENDENCIES:
            compact = signature.replace('timestamp with time zone', 'timestamptz')
            self.assertIn('revokeallonfunction'+compact+'from', normalized, signature)
            self.assertEqual(extension_statements().count('grant execute on function '+signature+' to altamam_fence_executor'), 1)
            self.assertEqual(extension_cleanup().count('revoke execute on function '+signature+' from altamam_fence_executor'), 1)

    def test_auth_and_strict_request_fail_before_database(self):
        req=request('submit')
        variants=[dict(req,confirm_revision='1'),dict(req,operation_id='a'*64),
            dict(req,content_digest='a'*64),dict(req,expected_revision='00'),dict(req,session_id=uid(0)),
            dict(req,official_date='2026-02-30'),dict(req,claims={})]
        for raw in [json.dumps(v).encode() for v in variants]+[b'{}', b' '*4097,
                json.dumps(req).encode()[:-1]+b',"action":"submit"}']:
            db=DB(req)
            with self.assertRaises(g.EditUnconfirmed): self.call(req,db,raw=raw)
            self.assertEqual(db.events,[])
        db=DB(req)
        with self.assertRaises(g.EditUnconfirmed): self.call(req,db,wrong=True)
        self.assertEqual(db.events,[])

    def test_no_ack_on_ambiguous_commit_or_policy_failure(self):
        req=request('submit')
        for fail in ('commit','durability','ticket',g.SUBMIT_SQL,g.RECEIPT_SQL):
            db=DB(req,fail=fail)
            with self.assertRaisesRegex(g.EditUnconfirmed,'^attendance edit outcome unconfirmed$'):
                self.call(req,db)
            self.assertIn('rollback',db.events)
            if fail!='commit': self.assertNotIn('commit',db.events)
            if fail in ('ticket','durability'): self.assertNotIn(g.SUBMIT_SQL,db.events)

    def test_receipt_correlations_are_mandatory(self):
        req=request('submit')
        for field in DB(req).receipt:
            db=DB(req); db.receipt[field]='wrong'
            with self.assertRaises(g.EditUnconfirmed): self.call(req,db)
            self.assertNotIn('commit',db.events)
            self.assertIn('rollback',db.events)

    def test_reject_unexpected_conflict_and_begin_evidence(self):
        req=request('submit')
        for result in (dict(result='conflict',ticket_id=uid(99),revision=1,status_id=uid(8),
                           previous_role='admin',operation_label='test',can_override=False),
                       dict(result='conflict',ticket_id=uid(6),revision=0,status_id=None,
                           previous_role=None,operation_label='test',can_override=True)):
            db=DB(req,conflict=True); original=db.fetchone
            db.fetchone=lambda: (result,) if db.last==g.SUBMIT_SQL else original()
            with self.assertRaises(g.EditUnconfirmed): self.call(req,db)
            self.assertNotIn('commit',db.events)
        req=request(); db=DB(req); original=db.fetchone
        db.fetchone=lambda: (dict(ticket_id=uid(6),revision=0,status_id=uid(7)),) if db.last==g.BEGIN_SQL else original()
        with self.assertRaises(g.EditUnconfirmed): self.call(req,db)
        self.assertNotIn('commit',db.events)


if __name__ == '__main__':
    unittest.main()
