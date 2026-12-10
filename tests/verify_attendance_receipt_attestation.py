import hashlib
import json
import pathlib
import sys
import unittest
from cryptography.exceptions import InvalidSignature
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import padding, rsa

sys.path.insert(0,str(pathlib.Path(__file__).resolve().parents[1]/'server'))
from attendance_receipt_attestation import ReceiptAttestor
from attendance_receipt_gateway import ReceiptUnconfirmed, RESTRICTED_RECEIPT_SQL, RECEIPT_SQL
from verify_attendance_receipt_gateway import request, DB, ISSUER, uid


class AttestationTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.key=rsa.generate_private_key(public_exponent=65537,key_size=3072)
        cls.deployment='a'*64

    def read(self, req, db, actor=None):
        return ReceiptAttestor(self.deployment,self.key).read(json.dumps(req).encode(),'token',
            issuer=ISSUER,verify_jwt=lambda token,issuer:dict(iss=issuer,
                sub=actor or req['actor_user_id'],session_id=req['session_id'],
                role='authenticated',is_anonymous=False),connect=lambda:db)

    def test_exact_commit_attestation_and_deployment_binding(self):
        req=request(); db=DB(req)
        body,sig=self.read(req,db)
        self.assertEqual(json.loads(body),dict(req,result='committed',revision='1'))
        self.assertEqual(db.events[-2:],['commit','close'])
        self.assertEqual(db.events.count(RESTRICTED_RECEIPT_SQL),1)
        self.assertNotIn(RECEIPT_SQL,db.events)
        self.assertEqual(len(sig),384)
        prefix=b'altamam-receipt-attestation-v1\n'+self.deployment.encode()+b'\n'
        public=self.key.public_key()
        public.verify(sig,prefix+body,padding.PKCS1v15(),hashes.SHA256())
        for changed in (prefix+body+b' ',prefix.replace(b'a'*64,b'b'*64)+body,
                        prefix+body.replace(req['request_id'].encode(),uid(99).encode())):
            with self.assertRaises(InvalidSignature):
                public.verify(sig,changed,padding.PKCS1v15(),hashes.SHA256())

    def test_missing_denied_or_failed_commit_returns_no_proof(self):
        req=request()
        for fail in ('commit','durability','missing','wrong-actor'):
            db=DB(req,fail)
            if fail=='missing': db.receipt=None
            with self.assertRaises(ReceiptUnconfirmed):
                self.read(req,db,uid(99) if fail=='wrong-actor' else None)
            self.assertNotIn(RECEIPT_SQL,db.events)

    def test_approval_rejects_bad_configuration(self):
        for bad in ('', 'A'*64, 'a'*63):
            with self.assertRaises(Exception):
                ReceiptAttestor(bad,self.key)
        with self.assertRaises(Exception):
            ReceiptAttestor(self.deployment,rsa.generate_private_key(public_exponent=65537,key_size=2048))

if __name__=='__main__': unittest.main()
