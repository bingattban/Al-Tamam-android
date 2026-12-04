"""Exercise bounded CI gate API recovery without changing protected tests."""
import contextlib
import io
import json
import ssl
import unittest
from unittest.mock import Mock, patch
from urllib.error import HTTPError, URLError

import wait_ci_gates as gates
from wait_ci_gates import REQUIRED
from verify_ci_parallel_gate import job, payload


class GateTransportRetry(unittest.TestCase):
    def exercise(self, effects, timeout=1800):
        clock = [0]
        delays = []
        def sleep(seconds):
            delays.append(seconds)
            clock[0] += seconds
        calls = Mock(side_effect=effects)
        with patch.object(gates, "urlopen", calls), \
                patch.object(gates.time, "monotonic", side_effect=lambda: clock[0]), \
                patch.object(gates.time, "sleep", side_effect=sleep), \
                contextlib.redirect_stdout(io.StringIO()) as output:
            error = None
            try:
                gates.wait_for_gates(object(), 42, 2, REQUIRED, timeout=timeout)
            except (OSError, ValueError) as exc:
                error = exc
        return error, delays, calls.call_count, output.getvalue()

    def response(self, value=None):
        data = payload(*(job(n) for n in REQUIRED)) if value is None else value
        return io.BytesIO(json.dumps(data).encode())

    def http(self, code, headers=None):
        return HTTPError("https://example.invalid", code, "fixture", headers or {}, None)

    def test_transient_http_errors_recover_only_on_verified_success(self):
        error, delays, calls, output = self.exercise([self.http(502), self.http(503), self.response()])
        self.assertIsNone(error)
        self.assertEqual((delays, calls), ([10, 20], 3))
        self.assertIn("HTTP 502", output)
        self.assertIn("PASS: all sibling gates succeeded", output)

    def test_transport_and_rate_limit_retry(self):
        error, delays, calls, output = self.exercise([
            URLError("temporary transport"), self.http(429, {"Retry-After": "75"}), self.response()])
        self.assertIsNone(error)
        self.assertEqual((delays, calls), ([10, 75], 3))
        self.assertIn("HTTP 429", output)

    def test_persistent_transient_failure_is_bounded(self):
        error, delays, calls, output = self.exercise([self.http(503) for _ in range(5)])
        self.assertIsInstance(error, OSError)
        self.assertIn("HTTP 503", str(error))
        self.assertEqual((delays, calls), ([10, 20, 40, 80], 5))
        self.assertNotIn("PASS:", output)

    def test_permanent_http_and_tls_errors_never_retry(self):
        for exc in (self.http(401), self.http(403), self.http(404),
                    URLError(ssl.SSLCertVerificationError("certificate"))):
            with self.subTest(exc=type(exc).__name__):
                error, delays, calls, output = self.exercise([exc])
                self.assertIsInstance(error, OSError)
                self.assertEqual((delays, calls), ([], 1))
                self.assertNotIn("PASS:", output)

    def test_rate_limit_cannot_exceed_deadline(self):
        error, delays, calls, output = self.exercise([self.http(429, {"Retry-After": "3600"})], timeout=30)
        self.assertIsInstance(error, TimeoutError)
        self.assertEqual((delays, calls), ([], 1))
        self.assertNotIn("PASS:", output)

    def test_failed_or_wrong_attempt_evidence_is_not_retried(self):
        for value in (payload(job(REQUIRED[0]), job(REQUIRED[1], conclusion="failure")),
                      payload(job(REQUIRED[0], run_attempt=1)),
                      dict(total_count=2, jobs=[job(REQUIRED[0])])):
            with self.subTest(value=value):
                error, delays, calls, output = self.exercise([self.response(value)])
                self.assertIsInstance(error, ValueError)
                self.assertEqual((delays, calls), ([], 1))
                self.assertNotIn("PASS:", output)

    def test_successful_pending_poll_resets_consecutive_failures(self):
        error, delays, calls, output = self.exercise([
            self.http(503), self.response(payload(job(REQUIRED[0]))),
            self.http(503), self.response()])
        self.assertIsNone(error)
        self.assertEqual((delays, calls), ([10, 10, 10], 4))
        self.assertIn("PASS:", output)


if __name__ == "__main__":
    unittest.main()
