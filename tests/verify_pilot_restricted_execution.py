"""Restricted SQL adapter contract; preserve original reference gateway tests."""
import json
from pathlib import Path
import sys
import unittest

sys.path.insert(0,str(Path(__file__).resolve().parents[1]/'server'))
from verify_fence_gateway import g, request, result, DB, ISSUER
from pilot_execution_candidate import candidate_statements, LOGIN, EXECUTOR


class RestrictedExecutionTests(unittest.TestCase):
    def call(self,r,db,mode=True):
        claims=dict(iss=ISSUER,sub=r['actor_user_id'],session_id=r['session_id'],
                    role='authenticated',is_anonymous=False)
        return json.loads(g.settle(json.dumps(r).encode(),'token',issuer=ISSUER,
                                   verify_jwt=lambda *args:claims,connect=lambda:db,
                                   restricted_execution=mode))

    def test_restricted_normal_and_override_no_ticket_read(self):
        for override in (False,True):
            r=request(override)
            db=DB(result(r))
            self.assertEqual(self.call(r,db)['result'],'fenced')
            calls=[event for event in db.events if isinstance(event,tuple)]
            sql,params=calls[-1]
            self.assertEqual(sql,g.RESTRICTED_OVERRIDE_SQL if override else g.RESTRICTED_NORMAL_SQL)
            self.assertEqual(sql.count('%s'),len(params))
            if override:
                self.assertEqual(params[-1],int(r['base_revision']))
            self.assertNotIn(g.TICKET_SQL,[c[0] for c in calls])
            self.assertEqual(db.events.count('commit'),1)

    def test_no_fallback_on_restricted_failure(self):
        r=request(True)
        db=DB(result(r),fail=g.RESTRICTED_OVERRIDE_SQL)
        with self.assertRaises(g.GatewayRejected):
            self.call(r,db)
        self.assertIn('rollback',db.events)
        self.assertNotIn('commit',db.events)
        self.assertNotIn(g.OVERRIDE_SQL,[e[0] for e in db.events if isinstance(e,tuple)])

    def test_mode_must_be_trusted_boolean(self):
        r=request()
        db=DB(result(r))
        with self.assertRaises(g.GatewayRejected):
            self.call(r,db,mode='restricted')
        self.assertEqual(db.events,[])

    def test_login_grants_only_wrapper_access(self):
        statements=candidate_statements()
        grants=[s for s in statements if s.startswith('grant ') and
                s.rsplit(' to ',1)[-1].split(',')[0]==LOGIN]
        self.assertEqual(len(grants),3)
        self.assertTrue(all(s.startswith(('grant usage on schema at_pilot_exec','grant execute on function at_pilot_exec.')) for s in grants))
        self.assertTrue(any(s.startswith('create role '+EXECUTOR+' nologin ') for s in statements))


if __name__=='__main__':
    unittest.main()
