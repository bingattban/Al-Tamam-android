"""Offline tests for shutdown ordering and admission accounting."""
from pathlib import Path
import sys
import threading
import unittest
from unittest.mock import Mock, patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / 'server'))
from fence_host import FenceHost
from fence_http_boundary import reject


class DrainTests(unittest.TestCase):
    def setUp(self):
        self.service = Mock()
        self.host = FenceHost(self.service, workers=1, response_timeout_ms=100)
        self.addCleanup(self.host.close)
        self.args = dict(method='POST',target='/v1/attendance/fence',headers=[],body=b'')

    def test_empty_drain_is_terminal_and_idempotent(self):
        self.assertTrue(self.host.drain(timeout_ms=0))
        self.assertTrue(self.host.drain(timeout_ms=0))
        self.assertEqual(self.host.request(**self.args).status,503)
        self.service.close.assert_not_called()

    def test_running_worker_blocks_drain_after_response_timeout(self):
        entered, release = threading.Event(), threading.Event()
        def handler(*args, **kwargs):
            entered.set()
            if not release.wait(5):
                raise RuntimeError('fixture deadline')
            return reject(503)
        caller = threading.Thread(target=lambda:self.host.request(**self.args))
        with patch('fence_host.handle_request', side_effect=handler):
            caller.start()
            try:
                self.assertTrue(entered.wait(2))
                caller.join(2)
                self.assertFalse(caller.is_alive())
                self.assertFalse(self.host.drain(timeout_ms=0))
                self.assertFalse(self.host.drain(timeout_ms=10))
                self.assertEqual(self.host.request(**self.args).status,503)
                self.service.close.assert_not_called()
            finally:
                release.set()
                caller.join(5)
            self.assertTrue(self.host.drain(timeout_ms=2000))
        self.service.close.assert_not_called()

    def test_submit_error_releases_slot_and_drain(self):
        with patch.object(self.host._pool,'submit',side_effect=RuntimeError('fixture')):
            self.assertEqual(self.host.request(**self.args).status,503)
        self.assertTrue(self.host.drain(timeout_ms=0))

    def test_worker_error_releases_slot_and_drain(self):
        with patch('fence_host.handle_request',side_effect=RuntimeError('fixture')):
            self.assertEqual(self.host.request(**self.args).status,503)
        self.assertTrue(self.host.drain(timeout_ms=2000))

    def test_bad_timeout_does_not_close_host(self):
        for value in (-1,True,60001,1.5):
            with self.assertRaises(ValueError):
                self.host.drain(timeout_ms=value)
        self.assertFalse(self.host._closed)


if __name__ == '__main__':
    unittest.main()
