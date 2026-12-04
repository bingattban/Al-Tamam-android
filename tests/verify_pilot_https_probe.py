"""Offline tests for the explicit unauthenticated HTTPS staging probe."""
import contextlib
from email.message import Message
import importlib.util
import io
from pathlib import Path
import ssl
import sys
import unittest
from unittest.mock import Mock, patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / 'server'))


@unittest.skipUnless(importlib.util.find_spec('jwt') and importlib.util.find_spec('cryptography'),
                     'JWT dependencies required by PostgreSQL acceptance')
class HttpsProbeTests(unittest.TestCase):
    def setUp(self):
        import cloud_pilot_https_probe as probe
        self.p = probe
        self.authority = 'pilot.example.test'
        self.response = Mock(version=11, status=401)
        self.response.headers = Message()
        expected = probe.reject(401)
        for name, value in (*expected.headers, ('Connection', 'close')):
            self.response.headers[name] = value
        self.response.read.return_value = expected.body
        self.connection = Mock()
        self.connection.sock.version.return_value = 'TLSv1.3'
        self.connection.sock.selected_alpn_protocol.return_value = 'http/1.1'
        self.connection.getresponse.return_value = self.response
        self.factory = Mock(return_value=self.connection)
        patcher = patch.object(probe, 'safe_tls_environment', return_value=True)
        self.environment = patcher.start()
        self.addCleanup(patcher.stop)

    def verify(self):
        self.p.verify(self.authority, connection_factory=self.factory)

    def test_exact_unauthenticated_request_and_tls_context(self):
        self.verify()
        args, kwargs = self.factory.call_args
        self.assertEqual(args, (self.authority,))
        self.assertEqual(kwargs['port'], 443)
        self.assertTrue(kwargs['context'].check_hostname)
        self.assertEqual(kwargs['context'].verify_mode, ssl.CERT_REQUIRED)
        self.assertEqual(kwargs['context'].minimum_version, ssl.TLSVersion.TLSv1_2)
        args, kwargs = self.connection.request.call_args
        self.assertEqual(args, ('POST', self.p.PATH))
        self.assertEqual(kwargs['body'], b'{}')
        self.assertNotIn('Authorization', kwargs['headers'])
        self.response.close.assert_called_once()
        self.connection.close.assert_called_once()

    def test_wrong_status_rejected_no_retry(self):
        for status in (200, 302, 403, 404, 503):
            with self.subTest(status=status):
                self.response.status = status
                self.factory.reset_mock()
                with self.assertRaises(Exception):
                    self.verify()
                self.factory.assert_called_once()

    def test_duplicate_or_unsafe_headers_rejected(self):
        for name, value in (('Content-Length', '99'), ('Transfer-Encoding', 'chunked'),
                            ('Content-Encoding', 'gzip'), ('Set-Cookie', 'x=y'),
                            ('Location', 'https://other.example.test')):
            with self.subTest(name=name):
                headers = Message()
                for k, v in self.response.headers.items():
                    headers[k] = v
                headers[name] = value
                with patch.object(self.response, 'headers', headers):
                    with self.assertRaises(Exception):
                        self.verify()

    def test_wrong_body_and_legacy_tls_rejected(self):
        self.response.read.return_value = b'other'
        with self.assertRaises(Exception):
            self.verify()
        self.connection.sock.version.return_value = 'TLSv1.1'
        self.connection.request.reset_mock()
        with self.assertRaises(Exception):
            self.verify()
        self.connection.request.assert_not_called()

    def test_invalid_authority_rejected_before_connect(self):
        for host in ('https://pilot.example.test', 'pilot.example.test:443',
                     'user@pilot.example.test', '127.0.0.1', 'pilot.example.test/path'):
            with self.subTest(host=host), self.assertRaises(Exception):
                self.p.verify(host, connection_factory=self.factory)
        self.factory.assert_not_called()

    def test_unsafe_environment_rejected_before_connect(self):
        self.environment.return_value = False
        with self.assertRaises(Exception):
            self.verify()
        self.factory.assert_not_called()

    def test_confirmation_and_redacted_result(self):
        args = ['--staging-authority', self.authority]
        with patch.object(self.p, 'verify') as verify:
            with contextlib.redirect_stderr(io.StringIO()), self.assertRaises(SystemExit):
                self.p.main(args)
            verify.assert_not_called()
            args.append('--confirm-unauthenticated-probe')
            output = io.StringIO()
            with contextlib.redirect_stdout(output):
                self.assertEqual(self.p.main(args), 0)
            self.assertIn('AUTH_DATABASE_AND_ANDROID_NOT_VERIFIED', output.getvalue())
            verify.side_effect = RuntimeError('SECRET_FIXTURE')
            output = io.StringIO()
            with contextlib.redirect_stdout(output):
                self.assertEqual(self.p.main(args), 1)
            self.assertEqual(output.getvalue().strip(), 'PILOT_HTTPS_PROBE_REJECTED')


if __name__ == '__main__':
    unittest.main()
