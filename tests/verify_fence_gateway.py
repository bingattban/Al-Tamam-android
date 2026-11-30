import importlib.util
import json
import pathlib
import unittest
from uuid import UUID
spec = importlib.util.spec_from_file_location('fence_gateway', pathlib.Path(__file__).resolve().parents[1] / 'server/fence_gateway.py')
g = importlib.util.module_from_spec(spec)
spec.loader.exec_module(g)
ISSUER = 'https://example.invalid/auth/v1'


def request(override=False):
    r = dict(protocol='attendance-override-fence-v1' if override else 'attendance-fence-v1', action='fence', request_id=str(UUID(int=1)), session_id=str(UUID(int=2)), organization_id=str(UUID(int=3)), actor_user_id=str(UUID(int=4)), employee_id=str(UUID(int=5)), official_date='2026-11-29', expected_revision='7', content_digest='a'*64)
    if override:
        r.update(original_session_id=str(UUID(int=6)), ticket_id=str(UUID(int=7)), status_id=str(UUID(int=8)), base_revision='2')
        r['content_digest'] = g.digest('attendance-status-v1', r['status_id'])
    r['operation_id'] = g.digest('attendance-sync-v1', r['organization_id'], r['employee_id'], r['official_date'], r['expected_revision'], r['content_digest'])
    return r


def result(r, committed=False):
    e = {key:r[key] for key in g.IDENTITY}
    out = dict(result='committed', receipt=dict(e, revision='8')) if committed else dict(e, result='fenced')
    if 'ticket_id' in r:
        out.update(ticket_id=r['ticket_id'], original_session_id=r['original_session_id'])
    return out


class DB:
    autocommit = False
    def __init__(self, response, base=2, fail=None, durable=True):
        self.response, self.base, self.fail = response, base, fail
        self.events = []
        self.durable = durable
    def cursor(self): return self
    def execute(self, sql, params=()):
        self.events.append((sql, params))
        if self.fail == 'execute' or self.fail == sql: raise OSError('secret')
        self.last = sql
    def fetchone(self):
        if self.last == g.DURABILITY_SQL: return (self.durable,)
        return (self.base,) if self.last == g.TICKET_SQL else (self.response,)
    def commit(self):
        self.events.append('commit')
        if self.fail == 'commit': raise OSError('secret')
    def rollback(self): self.events.append('rollback')
    def close(self): self.events.append('close')


class FenceGateway(unittest.TestCase):
    def call(self, r, db, claims=None, raw=None):
        def verify(token, issuer):
            self.assertEqual((token, issuer), ('token', ISSUER))
            if claims is not None: return claims
            return dict(iss=ISSUER, sub=r['actor_user_id'], session_id=r['session_id'], role='authenticated', is_anonymous=False)
        return g.settle(raw if raw is not None else json.dumps(r).encode(), 'token', issuer=ISSUER, verify_jwt=verify, connect=lambda:db)
    def test_both_protocols_and_outcomes(self):
        for override in (False, True):
            for committed in (False, True):
                r=request(override); db=DB(result(r,committed))
                reply=json.loads(self.call(r,db))
                self.assertEqual(reply, dict({k:v for k,v in r.items() if k!='action'}, result='committed' if committed else 'fenced', **({'revision':'8'} if committed else {})))
                self.assertEqual(db.events.count('commit'),1)
                self.assertNotIn('rollback',db.events)
                self.assertEqual(db.events[-2:], ['commit','close'])
                statements = [event[0] for event in db.events if isinstance(event, tuple)]
                self.assertEqual(statements[:6], ['SET TRANSACTION ISOLATION LEVEL READ COMMITTED', *g.TRANSACTION_POLICY, g.DURABILITY_SQL])
                self.assertEqual(statements[6],g.OVERRIDE_SQL if override else g.NORMAL_SQL)
                if override: self.assertEqual(statements[7],g.TICKET_SQL)
    def test_commit_or_sql_failure_is_inconclusive(self):
        for fail in ('execute','commit'):
            r=request(); db=DB(result(r),fail=fail)
            with self.assertRaisesRegex(g.GatewayRejected,'^fence outcome unconfirmed$'): self.call(r,db)
            self.assertEqual(db.events.count('rollback'),1)
            self.assertLessEqual(db.events.count('commit'),1)
    def test_durability_and_timeout_policy_fail_closed(self):
        r=request()
        for bad in (False, None, 'on', 1):
            with self.subTest(bad=bad):
                db=DB(result(r),durable=bad)
                with self.assertRaisesRegex(g.GatewayRejected,'^fence outcome unconfirmed$'): self.call(r,db)
                self.assertNotIn('commit',db.events)
                self.assertIn('rollback',db.events)
                self.assertFalse(any(isinstance(e,tuple) and e[0]==g.NORMAL_SQL for e in db.events))
        for setting in (*g.TRANSACTION_POLICY, g.DURABILITY_SQL):
            with self.subTest(setting=setting):
                db=DB(result(r),fail=setting)
                with self.assertRaises(g.GatewayRejected): self.call(r,db)
                self.assertNotIn('commit',db.events)
                self.assertIn('rollback',db.events)
                self.assertFalse(any(isinstance(e,tuple) and e[0]==g.NORMAL_SQL for e in db.events))

    def test_no_autocommit(self):
        r=request(); db=DB(result(r)); db.autocommit=True
        with self.assertRaises(g.GatewayRejected): self.call(r,db)
        self.assertNotIn('commit',db.events)
    def test_wrong_evidence_identity_or_revision(self):
        for field in g.IDENTITY | {'revision'}:
            r=request(); evidence=result(r,True); evidence['receipt'][field]='wrong'; db=DB(evidence)
            with self.assertRaises(g.GatewayRejected): self.call(r,db)
            self.assertNotIn('commit',db.events)
    def test_wrong_ticket_or_base_rolls_back(self):
        for field in ('ticket_id','original_session_id','base_revision'):
            r=request(True); evidence=result(r)
            if field!='base_revision': evidence[field]='wrong'
            db=DB(evidence,base=3 if field=='base_revision' else 2)
            with self.assertRaises(g.GatewayRejected): self.call(r,db)
            self.assertIn('rollback',db.events); self.assertNotIn('commit',db.events)
    def test_rejects_bad_requests_before_connect(self):
        r=request(); encoded=json.dumps(r).encode()
        variants=[encoded[:-1]+b',"action":"fence"}',encoded+b'{}',b'\xff',b' '*4097, json.dumps(dict(r, action='lookup')).encode(),json.dumps(dict(r, operation_id='b'*64)).encode(),json.dumps(dict(r, expected_revision='07')).encode(),json.dumps(dict(r, claims={})).encode()]
        for body in variants:
            db=DB(result(r))
            with self.assertRaises(g.GatewayRejected): self.call(r,db,raw=body)
            self.assertEqual(db.events,[])
    def test_authentication_required_before_database(self):
        r=request(); db=DB(result(r)); calls=[]
        def rejected(*args): raise ValueError('secret-token')
        with self.assertRaisesRegex(g.GatewayRejected,'^fence outcome unconfirmed$'):
            g.settle(json.dumps(r).encode(),'token',issuer=ISSUER,verify_jwt=rejected,connect=lambda:calls.append(1))
        self.assertEqual(calls,[])
        with self.assertRaises(g.GatewayRejected): self.call(r,db,claims={'iss':ISSUER,'sub':r['actor_user_id'],'session_id':'wrong'})
        self.assertEqual(db.events,[])
    def test_missing_or_extra_evidence_is_not_success(self):
        r=request()
        for bad in (None, {}, {'result':'unknown'}, dict(result(r), unexpected='x')):
            db=DB(bad)
            with self.assertRaises(g.GatewayRejected): self.call(r,db)
            self.assertNotIn('commit',db.events)

if __name__ == '__main__': unittest.main()
