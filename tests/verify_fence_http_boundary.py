"""Exercise HTTP boundary without a listener, remote connection or real credentials."""
import json
from pathlib import Path
import sys
import unittest
from unittest.mock import Mock
from uuid import UUID

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / 'server'))
import fence_gateway as gateway
import fence_http_boundary as http


class FenceHttpBoundaryTests(unittest.TestCase):
    def setUp(self):
        self.req = dict(protocol='attendance-fence-v1', action='fence',
                        request_id=str(UUID(int=1)), session_id=str(UUID(int=2)),
                        organization_id=str(UUID(int=3)), actor_user_id=str(UUID(int=4)),
                        employee_id=str(UUID(int=5)), official_date='2026-12-01',
                        expected_revision='0', content_digest='a'*64)
        self.req['operation_id'] = gateway.digest('attendance-sync-v1', self.req['organization_id'],
            self.req['employee_id'], self.req['official_date'], self.req['expected_revision'], self.req['content_digest'])
        self.body = json.dumps(self.req).encode('ascii')
        self.headers = [('Content-Type', 'application/json'), ('Content-Length', str(len(self.body))),
                        ('Authorization', 'Bearer aaa.bbb.ccc')]
        self.service = Mock()
        self.service.settle.return_value = json.dumps(dict(
            ((k, v) for k, v in self.req.items() if k != 'action'), result='fenced')).encode('ascii')

    def call(self, **changes):
        args = dict(method='POST', target=http.PATH, headers=self.headers, body=self.body)
        args.update(changes)
        return http.handle_request(self.service, **args)

    def test_exact_success_and_no_cache(self):
        result = self.call()
        self.assertEqual(result.status, 200)
        self.assertEqual(result.body, self.service.settle.return_value)
        self.service.settle.assert_called_once_with(self.body, 'aaa.bbb.ccc')
        self.assertEqual(dict(result.headers)['Cache-Control'], 'no-store')
        self.assertEqual(dict(result.headers)['Content-Length'], str(len(result.body)))

    def test_invalid_requests_never_reach_service(self):
        cases = [({'method':'GET'},405), ({'target':http.PATH+'?x=1'},404),
                 ({'headers':self.headers+[('authorization','Bearer other.x.y')]},400),
                 ({'headers':self.headers+[('Transfer-Encoding','chunked')]},400),
                 ({'headers':self.headers+[('Content-Encoding','gzip')]},400),
                 ({'headers':self.headers[:2]},401),
                 ({'headers':[('Content-Type','text/plain')]+self.headers[1:]},415),
                 ({'headers':[self.headers[0],('Content-Length','4097'),self.headers[2]]},413),
                 ({'headers':[self.headers[0],('Content-Length','01'),self.headers[2]]},400),
                 ({'body':self.body+b'x'},400),
                 ({'headers':self.headers+[('X-Test','bad\r\nvalue')]},400),
                 ({'headers':[self.headers[0],('Content-Length','2'),self.headers[2]],'body':b'{}'},400)]
        for changes,status in cases:
            with self.subTest(changes=changes):
                result = self.call(**changes)
                self.assertEqual(result.status,status)
                self.assertEqual(result.body,b'{"error":"fence outcome unconfirmed"}')
        self.service.settle.assert_not_called()

    def test_failure_is_opaque_and_not_retried(self):
        self.service.settle.side_effect = RuntimeError('private credentials and database details')
        result = self.call()
        self.assertEqual(result.status,503)
        self.assertNotIn(b'private',result.body)
        self.service.settle.assert_called_once()

    def test_reject_bad_service_responses(self):
        expected = json.loads(self.service.settle.return_value)
        for bad in (None, b'{}', b'{"result":"fenced","result":"committed"}',
                    json.dumps(dict(expected, actor_user_id=str(UUID(int=8)))).encode(),
                    json.dumps(dict(expected, result='committed', revision='9')).encode(),
                    json.dumps(dict(expected, secret='private')).encode()):
            self.service.settle.reset_mock()
            self.service.settle.return_value = bad
            self.assertEqual(self.call().status,503)
            self.service.settle.assert_called_once()

    def test_committed_requires_next_revision(self):
        expected = json.loads(self.service.settle.return_value)
        self.service.settle.return_value = json.dumps(dict(expected,result='committed',revision='1')).encode()
        self.assertEqual(self.call().status,200)


if __name__ == '__main__':
    unittest.main()
