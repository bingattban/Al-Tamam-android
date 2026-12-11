import base64
import json
import pathlib
import sys
import unittest
from unittest.mock import Mock
from cryptography.hazmat.primitives import hashes
from cryptography.hazmat.primitives.asymmetric import padding,rsa

sys.path.insert(0,str(pathlib.Path(__file__).resolve().parents[1]/'server'))
from attendance_receipt_attestation import ReceiptAttestor
from attendance_receipt_http import PATH, handle_signed_receipt, handle_receipt
from attendance_receipt_gateway import RESTRICTED_RECEIPT_SQL
from verify_attendance_receipt_gateway import request, DB, ISSUER

class SignedTransport(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.key=rsa.generate_private_key(public_exponent=65537,key_size=3072)

    def test_signed_envelope_preserves_exact_post_commit_bytes(self):
        req=request()
        db=DB(req)
        service=Mock()
        attestor=ReceiptAttestor('a'*64,self.key)
        service.signed_receipt.side_effect=lambda body,token:attestor.read(body,token,
            issuer=ISSUER,verify_jwt=lambda _,issuer:dict(iss=issuer,
            sub=req['actor_user_id'],session_id=req['session_id'],
            role='authenticated',is_anonymous=False),connect=lambda:db)
        body=json.dumps(req).encode()
        args=dict(method='POST',target=PATH,body=body,headers=[
            ('Content-Type','application/json'),('Content-Length',str(len(body))),
            ('Authorization','Bearer aaa.bbb.ccc')])
        response=handle_signed_receipt(service,**args)
        self.assertEqual(response.status,200)
        envelope=json.loads(response.body)
        self.assertEqual(set(envelope),{'protocol','receipt','signature'})
        self.assertEqual(envelope['protocol'],'attendance-receipt-attestation-v1')
        raw=base64.b64decode(envelope['receipt'],validate=True)
        signature=base64.b64decode(envelope['signature'],validate=True)
        self.key.public_key().verify(signature,b'altamam-receipt-attestation-v1\n'+b'a'*64+b'\n'+raw,
            padding.PKCS1v15(),hashes.SHA256())
        self.assertEqual(json.loads(raw),dict(req,result='committed',revision='1'))
        self.assertEqual(db.events[-2:],['commit','close'])
        self.assertEqual(db.events.count(RESTRICTED_RECEIPT_SQL),1)
        service.receipt.assert_not_called()
        service.reset_mock()
        for raw_reply,sig in ((raw,b'x'),(b'{}',signature),(raw,'wrong')):
            service.signed_receipt.side_effect=None
            service.signed_receipt.return_value=(raw_reply,sig)
            self.assertEqual(handle_signed_receipt(service,**args).status,503)
        service.signed_receipt.side_effect=RuntimeError('private')
        rejected=handle_signed_receipt(service,**args)
        self.assertEqual(rejected.status,503)
        self.assertNotIn(b'private',rejected.body)
        service.receipt.assert_not_called()
        service.reset_mock()
        self.assertEqual(handle_signed_receipt(service,**(args|{'target':PATH+'?x=1'})).status,404)
        service.signed_receipt.assert_not_called()
        service.receipt.assert_not_called()

if __name__=='__main__': unittest.main()
