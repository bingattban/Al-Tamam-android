"""Local sockets only, with disposable TLS certificate and mock runtime."""
from pathlib import Path
import socket
import ssl
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import Mock, patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / 'server'))
from fence_tls_admission import TlsAdmission
from fence_http_boundary import reply

AUTHORITY = 'pilot.example'
WIRE = (b'POST /v1/attendance/fence HTTP/1.1\r\nHost: pilot.example\r\n'
        b'Content-Length: 2\r\n\r\n{}')


class AdmissionTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        tmp = tempfile.TemporaryDirectory()
        cls.addClassCleanup(tmp.cleanup)
        cert = Path(tmp.name)/'cert.pem'
        key = Path(tmp.name)/'key.pem'
        subprocess.run(['openssl','req','-x509','-newkey','rsa:2048','-nodes',
                        '-keyout',str(key),'-out',str(cert),'-days','1',
                        '-subj','/CN=pilot.example','-addext','subjectAltName=DNS:pilot.example'],
                       check=True,capture_output=True,timeout=15)
        cls.context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        cls.context.minimum_version = ssl.TLSVersion.TLSv1_2
        cls.context.load_cert_chain(cert,key)
        cls.client = ssl.create_default_context(cafile=str(cert))

    def make(self, **kwargs):
        self.runtime = Mock()
        self.runtime.request.return_value=reply(200,b'{}')
        settings=dict(context=self.context,authority=AUTHORITY,workers=1,
                      handshake_timeout_ms=1000,request_timeout_ms=2000)
        settings.update(kwargs)
        pool=TlsAdmission(self.runtime,**settings)
        self.addCleanup(pool.drain,timeout_ms=5000)
        return pool

    def pair(self):
        a,b=socket.socketpair()
        self.addCleanup(a.close)
        self.addCleanup(b.close)
        b.settimeout(5)
        return a,b

    def test_local_tls_dispatch_and_terminal_drain(self):
        pool=self.make(handshake_timeout_ms=3000)
        a,b=self.pair()
        self.assertTrue(pool.offer(a))
        with self.client.wrap_socket(b,server_hostname=AUTHORITY) as tls:
            tls.sendall(WIRE)
            response=bytearray()
            while True:
                chunk=tls.recv(4096)
                if not chunk:
                    break
                response.extend(chunk)
        self.assertTrue(response.startswith(b'HTTP/1.1 200 OK\r\n'))
        self.runtime.request.assert_called_once()
        self.assertTrue(pool.drain(timeout_ms=3000))
        c,d=self.pair()
        self.assertFalse(pool.offer(c))
        self.assertEqual(c.fileno(),-1)

    def test_stalled_handshake_occupies_capacity_and_times_out(self):
        pool=self.make(handshake_timeout_ms=1500)
        a,b=self.pair()
        self.assertTrue(pool.offer(a))
        c,d=self.pair()
        self.assertFalse(pool.offer(c))
        self.assertEqual(c.fileno(),-1)
        self.assertFalse(pool.drain(timeout_ms=0))
        self.assertTrue(pool.drain(timeout_ms=5000))
        self.runtime.request.assert_not_called()
        self.assertEqual(a.fileno(),-1)

    def test_cleartext_does_not_dispatch(self):
        pool=self.make()
        a,b=self.pair()
        self.assertTrue(pool.offer(a))
        b.sendall(b'GET / HTTP/1.1\r\n\r\n')
        self.assertTrue(pool.drain(timeout_ms=5000))
        self.runtime.request.assert_not_called()

    def test_submit_failure_closes_socket_and_releases_capacity(self):
        pool=self.make()
        a,b=self.pair()
        with patch.object(pool._pool,'submit',side_effect=RuntimeError('fixture')):
            self.assertFalse(pool.offer(a))
        self.assertEqual(a.fileno(),-1)
        self.assertTrue(pool.drain(timeout_ms=0))

    def test_bad_configuration_rejected(self):
        for options in (dict(workers=True),dict(workers=17),
                        dict(handshake_timeout_ms=0),dict(request_timeout_ms=60001),
                        dict(context=self.client)):
            with self.subTest(options=options),self.assertRaises(ValueError):
                self.make(**options)


if __name__ == '__main__':
    unittest.main()
