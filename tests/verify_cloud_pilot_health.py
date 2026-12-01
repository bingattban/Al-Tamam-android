"""Test local liveness and watchdog withholding, never contact a remote server."""
import os
from pathlib import Path
import socket
import ssl
import sys
import threading
import unittest
from unittest.mock import Mock, patch

sys.path.insert(0,str(Path(__file__).resolve().parents[1]/'server'))
from fence_host import FenceHost
from fence_tls_admission import TlsAdmission
from fence_http_boundary import reject
from cloud_pilot_health import heartbeat_if_healthy


class WorkerHealthTests(unittest.TestCase):
    def test_timed_out_database_worker_still_counts_until_completion(self):
        entered,release=threading.Event(),threading.Event()
        def run(*args):
            entered.set()
            if not release.wait(5):
                raise RuntimeError('test deadline')
            return reject(503)
        host=FenceHost(Mock(),workers=1,response_timeout_ms=50)
        try:
            with patch.object(host,'_run',side_effect=run):
                self.assertEqual(host.request(method='POST',target='/v1/attendance/fence',
                                              headers=[],body=b'{}').status,503)
                self.assertTrue(entered.is_set())
                self.assertFalse(host.workers_healthy(max_age_ms=10))
                self.assertTrue(host.workers_healthy(max_age_ms=5000))
                release.set()
                self.assertTrue(host.drain(timeout_ms=5000))
                self.assertFalse(host.workers_healthy(max_age_ms=5000))
        finally:
            release.set()
            host.drain(timeout_ms=5000)

    def test_tls_worker_age_and_completion(self):
        entered,release=threading.Event(),threading.Event()
        def serve(sock,deadline):
            try:
                entered.set()
                release.wait(5)
            finally:
                sock.close()
        context=ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        context.minimum_version=ssl.TLSVersion.TLSv1_2
        pool=TlsAdmission(Mock(),context=context,authority='pilot.example',workers=1)
        a,b=socket.socketpair()
        try:
            with patch.object(pool,'_serve',side_effect=serve):
                self.assertTrue(pool.offer(a))
                self.assertTrue(entered.wait(2))
                self.assertTrue(pool.workers_healthy(max_age_ms=5000))
                # Controlled clock shift, not a timing-sensitive sleep.
                with patch('fence_tls_admission.time.monotonic',return_value=max(pool._started.values())+1):
                    self.assertFalse(pool.workers_healthy(max_age_ms=100))
                release.set()
                self.assertTrue(pool.drain(timeout_ms=5000))
                self.assertFalse(pool.workers_healthy(max_age_ms=5000))
        finally:
            release.set()
            pool.drain(timeout_ms=5000)
            a.close()
            b.close()

    def test_only_healthy_listener_emits_pulse(self):
        listener=Mock()
        rd,wr=os.pipe2(os.O_NONBLOCK|os.O_CLOEXEC)
        try:
            listener.workers_healthy.return_value=True
            self.assertTrue(heartbeat_if_healthy(listener,wr))
            self.assertEqual(os.read(rd,1),b'P')
            listener.workers_healthy.assert_called_once_with(tls_max_age_ms=45000,db_max_age_ms=45000)
            for result in (False,None,1):
                listener.workers_healthy.return_value=result
                self.assertFalse(heartbeat_if_healthy(listener,wr))
                with self.assertRaises(BlockingIOError):
                    os.read(rd,1)
            listener.workers_healthy.side_effect=RuntimeError('private')
            self.assertFalse(heartbeat_if_healthy(listener,wr))
            with self.assertRaises(BlockingIOError):
                os.read(rd,1)
        finally:
            os.close(rd)
            os.close(wr)

    def test_invalid_budgets_and_failed_pulse(self):
        listener=Mock()
        listener.workers_healthy.return_value=True
        for value in (True,0,120001):
            with self.assertRaises(ValueError):
                heartbeat_if_healthy(listener,3,db_max_age_ms=value)
        with patch('cloud_pilot_health.pulse',side_effect=OSError('closed')):
            self.assertFalse(heartbeat_if_healthy(listener,3))


if __name__=='__main__':
    unittest.main()
