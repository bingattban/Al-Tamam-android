import base64
import json
import pathlib
import sys
import socket
import ssl
import subprocess
import tempfile
import threading
import unittest
from unittest.mock import Mock
from cryptography.hazmat.primitives import hashes
from cryptography.hazmat.primitives.asymmetric import padding,rsa

sys.path.insert(0,str(pathlib.Path(__file__).resolve().parents[1]/'server'))
from attendance_receipt_attestation import ReceiptAttestor
from attendance_receipt_http import PATH, handle_signed_receipt, handle_receipt
from attendance_receipt_gateway import RESTRICTED_RECEIPT_SQL
from verify_attendance_receipt_gateway import request, DB, ISSUER
from verify_attendance_receipt_http import headers as request_headers
from fence_https_ingress import serve_one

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

    def test_local_tls_preserves_signed_envelope(self):
        body=json.dumps(request()).encode()
        raw=(f'POST {PATH} HTTP/1.1\r\nHost: pilot.example\r\n'
             + ''.join(f'{k}: {v}\r\n' for k,v in request_headers(body))+'\r\n').encode()+body
        with tempfile.TemporaryDirectory() as tmp:
            cert,key=pathlib.Path(tmp)/'cert.pem',pathlib.Path(tmp)/'key.pem'
            subprocess.run(['openssl','req','-x509','-newkey','rsa:2048','-nodes',
                '-keyout',str(key),'-out',str(cert),'-days','1','-subj','/CN=pilot.example',
                '-addext','subjectAltName=DNS:pilot.example'],check=True,capture_output=True,timeout=15)
            sc=ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER);sc.minimum_version=ssl.TLSVersion.TLSv1_2
            sc.load_cert_chain(cert,key)
            cc=ssl.create_default_context(cafile=str(cert))
            for enabled in (False,True):
                service=Mock()
                raw_reply=json.dumps(dict(request(),result='committed',revision='1')).encode()
                sig=self.key.sign(b'altamam-receipt-attestation-v1\n'+b'a'*64+b'\n'+raw_reply,padding.PKCS1v15(),hashes.SHA256())
                service.signed_receipt.return_value=(raw_reply,sig)
                runtime=Mock();runtime.request.side_effect=lambda **kw:handle_signed_receipt(service,**kw)
                a,b=socket.socketpair();a.settimeout(5);b.settimeout(5)
                errors=[]
                def server():
                    try:
                        with sc.wrap_socket(a,server_side=True) as tls:
                            kw={'expected_path':PATH} if enabled else {}
                            serve_one(tls,runtime,authority='pilot.example',timeout_ms=2000,**kw)
                    except Exception as exc:
                        errors.append(type(exc).__name__)
                thread=threading.Thread(target=server);thread.start()
                try:
                    with cc.wrap_socket(b,server_hostname='pilot.example') as tls:
                        tls.sendall(raw);received=bytearray()
                        while True:
                            chunk=tls.recv(4096)
                            if not chunk: break
                            received.extend(chunk)
                    self.assertTrue(received.startswith(b'HTTP/1.1 200' if enabled else b'HTTP/1.1 404'))
                    self.assertEqual(service.signed_receipt.call_count,1 if enabled else 0)
                    service.receipt.assert_not_called()
                    if enabled:
                        envelope=json.loads(bytes(received).split(b'\r\n\r\n',1)[1])
                        self.assertEqual(base64.b64decode(envelope['receipt']),raw_reply)
                        self.assertEqual(base64.b64decode(envelope['signature']),sig)
                finally:
                    b.close();thread.join(7);a.close()
                self.assertFalse(thread.is_alive());self.assertEqual(errors,[])


if __name__=='__main__': unittest.main()
