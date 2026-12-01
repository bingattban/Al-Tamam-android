"""Bounded wire parsing tests and real loopback TLS exchange."""
import os
from pathlib import Path
import socket
import ssl
import subprocess
import sys
import tempfile
import threading
import time
import unittest
from unittest.mock import Mock

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / 'server'))
from fence_https_ingress import FrameRejected, read_frame, serve_one
from fence_http_boundary import reply

AUTHORITY = 'pilot.example'
BASE = b'POST /v1/attendance/fence HTTP/1.1\r\nHost: pilot.example\r\nContent-Length: 2\r\n'
WIRE = BASE + b'\r\n{}'


class Reader:
    def __init__(self, data, chunk=4096):
        self.data = data
        self.chunk = chunk
    def settimeout(self, timeout):
        assert timeout > 0
    def recv(self, n):
        n = min(n,self.chunk)
        piece,self.data = self.data[:n],self.data[n:]
        return piece


class IngressTests(unittest.TestCase):
    def parse(self, data, chunk=4096, timeout=2):
        return read_frame(Reader(data,chunk),authority=AUTHORITY,
                          deadline=time.monotonic()+timeout)

    def test_fragmented_valid_frame(self):
        result = self.parse(WIRE,1)
        self.assertEqual(result['body'],b'{}')
        self.assertEqual(result['headers'],(('Host',AUTHORITY),('Content-Length','2')))

    def test_reject_bad_framing_and_authority(self):
        for wire in (
            BASE+b'content-length: 2\r\n\r\n{}',
            BASE+b'Transfer-Encoding: chunked\r\n\r\n{}',
            BASE+b'Expect: 100-continue\r\n\r\n{}',
            BASE+b' Bad: folded\r\n\r\n{}',
            BASE+b'X-Forwarded-Host: evil.example\r\n\r\n{}',
            WIRE.replace(b'pilot.example',b'other.example'),
            WIRE.replace(b'Content-Length: 2',b'Content-Length: 02'),
            WIRE.replace(b'HTTP/1.1',b'HTTP/1.0'),
            WIRE.replace(b'\r\n',b'\n'),
            WIRE+b'EXTRA',WIRE[:-1],
        ):
            with self.subTest(wire=wire[:100]), self.assertRaises(FrameRejected):
                self.parse(wire)

    def test_limits_and_expired_deadline(self):
        for wire in (BASE+b'X-Large: '+b'x'*65536+b'\r\n\r\n{}',
                     WIRE.replace(b'Length: 2',b'Length: 4097')):
            with self.assertRaises(FrameRejected) as caught:
                self.parse(wire)
            self.assertEqual(caught.exception.status,413)
        with self.assertRaises(TimeoutError):
            self.parse(WIRE,timeout=-1)

    def test_plain_socket_not_dispatched(self):
        left,right = socket.socketpair()
        runtime = Mock()
        try:
            serve_one(left,runtime,authority=AUTHORITY)
            runtime.request.assert_not_called()
            self.assertEqual(left.fileno(),-1)
        finally:
            left.close()
            right.close()

    def test_real_tls_socketpair(self):
        # Disposable local cert; no public endpoints or actual DB.
        with tempfile.TemporaryDirectory() as tmp:
            cert=Path(tmp)/'cert.pem'
            key=Path(tmp)/'key.pem'
            subprocess.run(['openssl','req','-x509','-newkey','rsa:2048',
                            '-nodes','-keyout',str(key),'-out',str(cert),
                            '-days','1','-subj','/CN=pilot.example',
                            '-addext','subjectAltName=DNS:pilot.example'],
                           check=True,capture_output=True,timeout=15)
            sc=ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
            sc.minimum_version=ssl.TLSVersion.TLSv1_2
            sc.load_cert_chain(cert,key)
            cc=ssl.create_default_context(cafile=str(cert))
            cc.minimum_version=ssl.TLSVersion.TLSv1_2
            for wire, expected in ((WIRE,b'200 OK'),
                                   (BASE+b'content-length: 2\r\n\r\n{}',b'400 Bad Request')):
                with self.subTest(expected=expected):
                    a,b=socket.socketpair()
                    a.settimeout(5)
                    b.settimeout(5)
                    runtime=Mock()
                    runtime.request.return_value=reply(200,b'{}')
                    errors=[]
                    def server():
                        try:
                            with sc.wrap_socket(a,server_side=True) as tls:
                                serve_one(tls,runtime,authority=AUTHORITY,timeout_ms=2000)
                        except Exception as exc:
                            errors.append(type(exc).__name__)
                    thread=threading.Thread(target=server)
                    thread.start()
                    try:
                        with cc.wrap_socket(b,server_hostname=AUTHORITY) as tls:
                            tls.sendall(wire)
                            data=bytearray()
                            while True:
                                chunk=tls.recv(4096)
                                if not chunk:
                                    break
                                data.extend(chunk)
                            self.assertTrue(data.startswith(b'HTTP/1.1 '+expected))
                            self.assertIn(b'Connection: close\r\n',data)
                        if expected==b'200 OK':
                            runtime.request.assert_called_once()
                        else:
                            runtime.request.assert_not_called()
                    finally:
                        b.close()
                        thread.join(7)
                        a.close()
                    self.assertFalse(thread.is_alive())
                    self.assertEqual(errors,[])


if __name__=='__main__':
    unittest.main()
