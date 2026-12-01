"""Offline host tests; no listener, external network or real database."""
import json
from pathlib import Path
import sys
import threading
import unittest
from unittest.mock import Mock
from uuid import UUID

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / 'server'))
import fence_gateway as gateway
import fence_http_boundary as boundary
from fence_host import FenceHost


class FenceHostTests(unittest.TestCase):
    def setUp(self):
        req = dict(protocol='attendance-fence-v1', action='fence',
                   request_id=str(UUID(int=1)), session_id=str(UUID(int=2)),
                   organization_id=str(UUID(int=3)), actor_user_id=str(UUID(int=4)),
                   employee_id=str(UUID(int=5)), official_date='2026-12-01',
                   expected_revision='0', content_digest='a'*64)
        req['operation_id'] = gateway.digest('attendance-sync-v1', req['organization_id'],
            req['employee_id'], req['official_date'], req['expected_revision'], req['content_digest'])
        body = json.dumps(req).encode('ascii')
        self.request = dict(method='POST', target=boundary.PATH, body=body,
            headers=[('Content-Type','application/json'),('Content-Length',str(len(body))),
                     ('Authorization','Bearer aaa.bbb.ccc')])
        self.result = json.dumps(dict(((k,v) for k,v in req.items() if k != 'action'),
                                     result='fenced')).encode('ascii')
        self.service = Mock()
        self.service.settle.return_value = self.result

    def host(self, **kw):
        host = FenceHost(self.service, **kw)
        self.addCleanup(host.close)
        return host

    def test_exact_reply_and_closed_host(self):
        host = self.host(workers=1, response_timeout_ms=2000)
        response = host.request(**self.request)
        self.assertEqual(response.status, 200)
        self.assertEqual(response.body, self.result)
        self.service.settle.assert_called_once_with(self.request['body'], 'aaa.bbb.ccc')
        host.close()
        host.close()
        self.assertEqual(host.request(**self.request).status, 503)
        self.service.settle.assert_called_once()

    def test_reject_oversized_before_dispatch(self):
        host = self.host()
        self.assertEqual(host.request(**dict(self.request, body=b'x'*4097)).status,413)
        self.assertEqual(host.request(**dict(self.request, headers=[('x','a'*65537)])).status,400)
        self.assertEqual(host.request(**dict(self.request, headers=[('x','y')]*65)).status,400)
        self.assertEqual(host.request(**dict(self.request, target='x'*257)).status,400)
        self.service.settle.assert_not_called()

    def test_timeout_keeps_capacity_occupied_until_worker_really_finishes(self):
        entered, release = threading.Event(), threading.Event()
        def settle(body, token):
            entered.set()
            if not release.wait(5):
                raise RuntimeError('test worker safety timeout')
            return self.result
        self.service.settle.side_effect = settle
        host = self.host(workers=1, response_timeout_ms=500)
        self.addCleanup(release.set)
        # Real worker stays blocked; the response deadline expires independently.
        response = host.request(**self.request)
        self.assertTrue(entered.is_set())
        self.assertEqual(response.status,503)
        self.assertEqual(response.body,b'{"error":"fence outcome unconfirmed"}')
        self.assertEqual(host.request(**self.request).status,503)
        self.service.settle.assert_called_once()
        release.set()
        # Explicit test-only drain so the assertion does not depend on sleeps.
        host._pool.shutdown(wait=True)
        self.assertTrue(host._slots.acquire(blocking=False))
        host._slots.release()
        self.service.settle.assert_called_once()

    def test_overload_does_not_dispatch_second_request(self):
        entered, release = threading.Event(), threading.Event()
        def settle(body, token):
            entered.set()
            if not release.wait(5):
                raise RuntimeError('test worker safety timeout')
            return self.result
        self.service.settle.side_effect = settle
        host = self.host(workers=1, response_timeout_ms=3000)
        results = []
        caller = threading.Thread(target=lambda:results.append(host.request(**self.request)))
        caller.start()
        try:
            self.assertTrue(entered.wait(2))
            self.assertEqual(host.request(**self.request).status,503)
            self.service.settle.assert_called_once()
        finally:
            release.set()
            caller.join(5)
        self.assertFalse(caller.is_alive())
        self.assertEqual([r.status for r in results],[200])

    def test_service_exception_is_opaque(self):
        host = self.host(response_timeout_ms=2000)
        self.service.settle.side_effect = RuntimeError('private credential')
        result = host.request(**self.request)
        self.assertEqual(result.status,503)
        self.assertNotIn(b'private',result.body)
        self.service.settle.assert_called_once()

    def test_invalid_configuration(self):
        for kw in (dict(workers=0),dict(workers=True),dict(workers=17),
                   dict(response_timeout_ms=0),dict(response_timeout_ms=60001)):
            with self.assertRaises(ValueError):
                FenceHost(self.service,**kw)


if __name__ == '__main__':
    unittest.main()
