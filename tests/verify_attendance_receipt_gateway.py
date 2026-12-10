import json
import pathlib
import sys
import unittest
from uuid import UUID

sys.path.insert(0,str(pathlib.Path(__file__).resolve().parents[1]/'server'))
import attendance_receipt_gateway as g
from fence_gateway import digest, IDENTITY

ISSUER='https://example.invalid/auth/v1'
def uid(n): return str(UUID(int=n))

def request():
    req=dict(protocol=g.PROTOCOL,action='lookup',request_id=uid(1),session_id=uid(2),
        organization_id=uid(3),actor_user_id=uid(4),employee_id=uid(5),
        official_date='2026-12-09',expected_revision='0',content_digest=digest('attendance-status-v1',uid(7)))
    req['operation_id']=digest('attendance-sync-v1',req['organization_id'],req['employee_id'],
        req['official_date'],req['expected_revision'],req['content_digest'])
    return req

class DB:
    autocommit=False
    def __init__(self,req,fail=None):
        self.events=[]; self.fail=fail
        self.receipt=dict({k:req[k] for k in IDENTITY},revision='1')
    def cursor(self): return self
    def execute(self,sql,args=()):
        self.events.append(sql); self.last=sql
        if sql in (g.RECEIPT_SQL,g.RESTRICTED_RECEIPT_SQL): self.args=args
    def fetchone(self):
        if self.last==g.DURABILITY_SQL: return (self.fail!='durability',)
        if self.last in (g.RECEIPT_SQL,g.RESTRICTED_RECEIPT_SQL): return (self.receipt,)
        raise AssertionError('unexpected query')
    def close(self): self.events.append('close')
    def rollback(self): self.events.append('rollback')
    def commit(self):
        self.events.append('commit')
        if self.fail=='commit': raise OSError('private')

class ReceiptGateway(unittest.TestCase):
    def call(self,req,db,raw=None,actor=None,restricted=False):
        return json.loads(g.lookup(json.dumps(req).encode() if raw is None else raw,'token',
            issuer=ISSUER,verify_jwt=lambda token,issuer:dict(iss=issuer,
            sub=actor or req['actor_user_id'],session_id=req['session_id'],
            role='authenticated',is_anonymous=False),connect=lambda:db,restricted_execution=restricted))

    def test_exact_receipt_only_after_commit(self):
        req=request(); db=DB(req)
        self.assertEqual(self.call(req,db),dict(req,result='committed',revision='1'))
        self.assertEqual(db.events[-2:],['commit','close'])
        self.assertEqual(db.events.count(g.RECEIPT_SQL),1)
        self.assertEqual(db.args[3:],(req['employee_id'],req['official_date'],0,req['content_digest'],req['operation_id']))
        self.assertEqual(db.events,['SET TRANSACTION ISOLATION LEVEL READ COMMITTED',
            *g.TRANSACTION_POLICY,g.DURABILITY_SQL,g.RECEIPT_SQL,'close','commit','close'])

    def test_invalid_request_or_actor_never_opens_db(self):
        req=request()
        variants=[dict(req,action='fence'),dict(req,protocol='attendance-edit-v1'),
            dict(req,expected_revision='00'),dict(req,official_date='2026-02-30'),
            dict(req,operation_id='a'*64),dict(req,content_digest='A'*64),
            dict(req,session_id=uid(0)),dict(req,claims='x')]
        for raw in [json.dumps(x).encode() for x in variants]+[b'{}',b' '*4097,
            json.dumps(req).encode()[:-1]+b',"action":"lookup"}']:
            db=DB(req)
            with self.assertRaises(g.ReceiptUnconfirmed): self.call(req,db,raw=raw)
            self.assertEqual(db.events,[])
        db=DB(req)
        with self.assertRaises(g.ReceiptUnconfirmed): self.call(req,db,actor=uid(99))
        self.assertEqual(db.events,[])

    def test_missing_or_mismatched_receipt_and_transaction_failure(self):
        req=request()
        for field in (*IDENTITY,'revision','missing','extra'):
            db=DB(req)
            if field=='missing': db.receipt=None
            else: db.receipt[field]='wrong'
            with self.assertRaisesRegex(g.ReceiptUnconfirmed,'^attendance receipt outcome unconfirmed$'):
                self.call(req,db)
            self.assertNotIn('commit',db.events)
            self.assertIn('rollback',db.events)
        for fail in ('durability','commit'):
            db=DB(req,fail)
            with self.assertRaises(g.ReceiptUnconfirmed): self.call(req,db)
            self.assertIn('rollback',db.events)

    def test_restricted_lookup_never_falls_back(self):
        req=request(); db=DB(req)
        self.assertEqual(self.call(req,db,restricted=True),dict(req,result='committed',revision='1'))
        self.assertEqual(db.events.count(g.RESTRICTED_RECEIPT_SQL),1)
        self.assertNotIn(g.RECEIPT_SQL,db.events)
        db=DB(req); db.receipt=None
        with self.assertRaises(g.ReceiptUnconfirmed):
            self.call(req,db,restricted=True)
        self.assertNotIn(g.RECEIPT_SQL,db.events)
        self.assertEqual(db.events.count(g.RESTRICTED_RECEIPT_SQL),1)
        db=DB(req)
        with self.assertRaises(g.ReceiptUnconfirmed):
            self.call(req,db,restricted='true')
        self.assertEqual(db.events,[])
        db=DB(req)
        with self.assertRaises(g.ReceiptUnconfirmed):
            self.call(dict(req,restricted_execution='false'),db,restricted=True)
        self.assertEqual(db.events,[])

    def test_wrapper_is_disposable_and_adds_no_table_rights(self):
        from pilot_edit_execution_candidate import (RECEIPT, RECEIPT_DEFINITION,
            extension_statements, extension_cleanup, DEPENDENCIES, POSTFLIGHT)
        from pilot_execution_candidate import DEPENDENCIES as BASE
        self.assertIn('at_private.lookup_attendance_receipt(uuid,jsonb,text,uuid,date,bigint,text,text)',BASE)
        self.assertNotIn('at_private.lookup_attendance_receipt(uuid,jsonb,text,uuid,date,bigint,text,text)',DEPENDENCIES)
        self.assertIn('return at_private.lookup_attendance_receipt(',RECEIPT_DEFINITION)
        self.assertIn("session_user<>'altamam_fence_gateway'",RECEIPT_DEFINITION)
        self.assertIn(RECEIPT_DEFINITION,extension_statements())
        # Guard the actual SQL string: a single dollar delimiter is invalid.
        self.assertEqual(RECEIPT_DEFINITION.count('$$'),2)
        self.assertIn("set search_path='' as $$\nbegin\n",RECEIPT_DEFINITION)
        self.assertTrue(RECEIPT_DEFINITION.strip().endswith('end; $$;'))
        self.assertIn('grant execute on function '+RECEIPT+' to altamam_fence_gateway',extension_statements())
        self.assertIn('drop function '+RECEIPT,extension_cleanup())
        self.assertIn(RECEIPT,POSTFLIGHT)
        self.assertIn("revoke all on function "+RECEIPT+" from public,anon,authenticated,service_role,supabase_auth_admin",extension_statements())

if __name__=='__main__': unittest.main()
