"""Explicit listener lifecycle tested over loopback; no external services."""
from pathlib import Path
import socket
import ssl
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import Mock, patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / 'server'))
from cloud_pilot_listener import PilotListener
from fence_http_boundary import reply

AUTHORITY='pilot.example'
WIRE=(b'POST /v1/attendance/fence HTTP/1.1\r\nHost: pilot.example\r\n'
      b'Content-Length: 2\r\n\r\n{}')


class PilotListenerTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        tmp=tempfile.TemporaryDirectory()
        cls.addClassCleanup(tmp.cleanup)
        cert=Path(tmp.name)/'cert.pem'
        key=Path(tmp.name)/'key.pem'
        subprocess.run(['openssl','req','-x509','-newkey','rsa:2048','-nodes',
                        '-keyout',str(key),'-out',str(cert),'-days','1',
                        '-subj','/CN=pilot.example','-addext','subjectAltName=DNS:pilot.example'],
                       check=True,capture_output=True,timeout=15)
        cls.context=ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        cls.context.minimum_version=ssl.TLSVersion.TLSv1_2
        cls.context.load_cert_chain(cert,key)
        cls.client=ssl.create_default_context(cafile=str(cert))

    def make(self):
        sock=socket.socket(socket.AF_INET,socket.SOCK_STREAM)
        self.addCleanup(sock.close)
        sock.bind(('127.0.0.1',0))
        sock.listen(4)
        self.address=sock.getsockname()
        self.runtime=Mock(state='active')
        self.runtime.request.return_value=reply(200,b'{}')
        self.runtime.shutdown.return_value=True
        listener=PilotListener(sock,self.runtime,context=self.context,
                               authority=AUTHORITY,workers=1,
                               handshake_timeout_ms=1500,request_timeout_ms=2000)
        self.addCleanup(listener.shutdown,timeout_ms=5000)
        return listener

    def test_real_loopback_tls_dispatch_and_shutdown(self):
        listener=self.make()
        listener.start()
        with socket.create_connection(self.address,timeout=5) as raw:
            with self.client.wrap_socket(raw,server_hostname=AUTHORITY) as tls:
                tls.sendall(WIRE)
                response=bytearray()
                while True:
                    chunk=tls.recv(4096)
                    if not chunk:
                        break
                    response.extend(chunk)
        self.assertTrue(response.startswith(b'HTTP/1.1 200 OK\r\n'))
        self.runtime.request.assert_called_once()
        self.assertTrue(listener.shutdown(timeout_ms=5000))
        self.assertTrue(listener.shutdown())
        self.runtime.shutdown.assert_called_once()
        self.assertFalse(listener.failed)
        with self.assertRaises(RuntimeError):
            listener.start()

    def test_runtime_must_be_active_before_start(self):
        listener=self.make()
        self.runtime.state='prepared'
        with self.assertRaises(RuntimeError):
            listener.start()
        self.assertTrue(listener.shutdown())
        self.runtime.request.assert_not_called()

    def test_drain_failure_keeps_runtime_open(self):
        listener=self.make()
        with patch.object(listener._admission,'drain',side_effect=[False,True]):
            self.assertFalse(listener.shutdown(timeout_ms=0))
            self.runtime.shutdown.assert_not_called()
            self.assertTrue(listener.shutdown(timeout_ms=1000))
            self.runtime.shutdown.assert_called_once()
        self.assertTrue(listener._admission.drain())

    def test_runtime_incomplete_shutdown_can_be_retried(self):
        listener=self.make()
        self.runtime.shutdown.side_effect=[False,True]
        self.assertFalse(listener.shutdown())
        self.assertTrue(listener.shutdown())
        self.assertEqual(self.runtime.shutdown.call_count,2)
        with self.assertRaises(RuntimeError):
            listener.start()

    def test_no_double_start_and_invalid_timeout(self):
        listener=self.make()
        listener.start()
        with self.assertRaises(RuntimeError):
            listener.start()
        with self.assertRaises(ValueError):
            listener.shutdown(timeout_ms=True)
        self.assertTrue(listener.shutdown(timeout_ms=5000))


if __name__=='__main__':
    unittest.main()
