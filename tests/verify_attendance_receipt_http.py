"""Receipt-only HTTP checks and local TLS framing with a synthetic response."""
import json
import pathlib
import socket
import ssl
import subprocess
import sys
import tempfile
import threading
import unittest
from unittest.mock import Mock
from uuid import UUID

sys.path.insert(0,str(pathlib.Path(__file__).resolve().parents[1]/'server'))
from attendance_receipt_gateway import PROTOCOL
from attendance_receipt_http import PATH, handle_receipt
from fence_https_ingress import serve_one
from fence_http_boundary import handle_request
from attendance_edit_http import handle_edit
from fence_gateway import digest


def uid(n): return str(UUID(int=n))


def request():
    req=dict(protocol=PROTOCOL,action='lookup',request_id=uid(1),session_id=uid(2),
             organization_id=uid(3),actor_user_id=uid(4),employee_id=uid(5),
             official_date='2026-12-09',expected_revision='0',
             content_digest=digest('attendance-status-v1',uid(7)))
    req['operation_id']=digest('attendance-sync-v1',req['organization_id'],req['employee_id'],
        req['official_date'],req['expected_revision'],req['content_digest'])
    return req


def headers(body):
    return [('Content-Type','application/json'),('Content-Length',str(len(body))),
            ('Authorization','Bearer aaa.bbb.ccc')]


class ReceiptHttp(unittest.TestCase):
    def test_exact_reply_only_and_no_retry(self):
        req=request(); body=json.dumps(req).encode()
        service=Mock()
        args=dict(method='POST',target=PATH,headers=headers(body),body=body)
        expected=dict(req,result='committed',revision='1')
        service.receipt.return_value=json.dumps(expected).encode()
        response=handle_receipt(service,**args)
        self.assertEqual(response.status,200)
        self.assertEqual(json.loads(response.body),expected)
        self.assertEqual(dict(response.headers)['Cache-Control'],'no-store')
        service.receipt.assert_called_once_with(body,'aaa.bbb.ccc')
        for change in (dict(result='fenced'),dict(revision='2'),dict(session_id=uid(99)),
                       dict(request_id=uid(99)),dict(extra='bad'),dict(action='fence')):
            service.reset_mock()
            service.receipt.return_value=json.dumps(expected|change).encode()
            self.assertEqual(handle_receipt(service,**args).status,503)
            service.receipt.assert_called_once()
        service.reset_mock()
        service.receipt.side_effect=RuntimeError('private detail')
        response=handle_receipt(service,**args)
        self.assertEqual(response.status,503)
        self.assertNotIn(b'private',response.body)
        service.receipt.assert_called_once()
        service.settle.assert_not_called()
        service.edit.assert_not_called()

    def test_other_routes_and_bad_requests_never_reach_service(self):
        service=Mock(); body=json.dumps(request()).encode()
        args=dict(method='POST',target=PATH,headers=headers(body),body=body)
        self.assertEqual(handle_request(service,**args).status,404)
        self.assertEqual(handle_edit(service,**args).status,404)
        for change,status in (({'target':PATH+'?x=1'},404),({'method':'GET'},405),
            ({'headers':headers(body)+[('Authorization','Bearer x.y.z')]},400),
            ({'headers':headers(body)[:2]},401),
            ({'body':b'{}','headers':headers(b'{}')},400)):
            self.assertEqual(handle_receipt(service,**(args|change)).status,status)
        service.receipt.assert_not_called()

    def test_local_tls_requires_explicit_receipt_route(self):
        body=json.dumps(request()).encode()
        raw=(f'POST {PATH} HTTP/1.1\r\nHost: pilot.example\r\n'
             + ''.join(f'{k}: {v}\r\n' for k,v in headers(body))+'\r\n').encode()+body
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
                service.receipt.return_value=json.dumps(dict(request(),result='committed',revision='1')).encode()
                runtime=Mock();runtime.request.side_effect=lambda **kw:handle_receipt(service,**kw)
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
                    self.assertEqual(service.receipt.call_count,1 if enabled else 0)
                finally:
                    b.close();thread.join(7);a.close()
                self.assertFalse(thread.is_alive());self.assertEqual(errors,[])


if __name__=='__main__': unittest.main()
