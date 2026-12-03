"""Offline composition and lifecycle tests; no external calls or real secrets."""
import importlib.util
from pathlib import Path
import sys
import unittest
from unittest.mock import Mock, patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / 'server'))


@unittest.skipUnless(importlib.util.find_spec('jwt') and importlib.util.find_spec('cryptography'),
                     'JWT dependencies required by the PostgreSQL acceptance gate')
class PilotRuntimeTests(unittest.TestCase):
    def setUp(self):
        import cloud_pilot_runtime as runtime
        self.runtime = runtime
        self.settings = dict(trusted_project_ref='x'*20, state_directory='/synthetic',
                             ca_sha256='a'*64)
        self.password = Mock()
        self.connector = Mock()
        self.issuer = 'https://'+'x'*20+'.supabase.co/auth/v1'
        self.plan = self.patch('prepare_pilot', return_value=dict(issuer=self.issuer,
                              revocation_path='/synthetic/revoked.txt'))
        self.factory = self.patch('PilotConnectionFactory')
        self.service_type = self.patch('FenceService')
        self.host_type = self.patch('FenceHost')
        self.service = self.service_type.return_value
        self.host = self.host_type.return_value
        self.host.drain.return_value = True
        self.args = dict(method='POST',target='/v1/attendance/fence',headers=[],body=b'')

    def patch(self, name, **kwargs):
        p = patch.object(self.runtime, name, **kwargs)
        result = p.start()
        self.addCleanup(p.stop)
        return result

    def make(self):
        return self.runtime.PilotRuntime(**self.settings, password_provider=self.password,
                                         connector=self.connector, workers=2)

    def test_offline_construction_and_explicit_refresh(self):
        rt = self.make()
        self.plan.assert_called_once_with(**self.settings)
        self.factory.assert_called_once_with(**self.settings,password_provider=self.password,
                                             connector=self.connector)
        self.service_type.assert_called_once_with(self.issuer,connect=self.factory.return_value,
                            revocation_path='/synthetic/revoked.txt',max_inflight=2,restricted_execution=True)
        self.host_type.assert_called_once_with(self.service,workers=2,response_timeout_ms=25000)
        self.assertEqual(rt.state,'prepared')
        self.password.assert_not_called()
        self.connector.assert_not_called()
        self.service.refresh_keys.assert_not_called()
        self.assertEqual(rt.request(**self.args).status,503)
        self.host.request.assert_not_called()
        rt.refresh_keys()
        self.assertEqual(rt.state,'active')
        self.assertIs(rt.request(**self.args),self.host.request.return_value)
        self.host.request.assert_called_once_with(**self.args)

    def test_refresh_failure_pauses_and_manual_recovery(self):
        rt=self.make()
        rt.refresh_keys()
        self.service.refresh_keys.side_effect=RuntimeError('private secret')
        with self.assertRaisesRegex(self.runtime.PilotConfigRejected,'^cloud pilot runtime rejected$'):
            rt.refresh_keys()
        self.assertEqual(rt.state,'paused')
        self.assertEqual(rt.request(**self.args).status,503)
        self.host.request.assert_not_called()
        self.service.refresh_keys.side_effect=None
        rt.refresh_keys()
        self.assertEqual(rt.state,'active')

    def test_revoke_requires_refresh_and_failure_is_latched(self):
        rt=self.make()
        rt.refresh_keys()
        rt.revoke_key('key-one')
        self.service.revoke_key.assert_called_once_with('key-one')
        self.assertEqual(rt.state,'paused')
        self.assertEqual(rt.request(**self.args).status,503)
        rt.refresh_keys()
        self.service.revoke_key.side_effect=RuntimeError('disk failure')
        with self.assertRaises(self.runtime.PilotConfigRejected):
            rt.revoke_key('key-two')
        self.assertEqual(rt.state,'failed')
        with self.assertRaises(self.runtime.PilotConfigRejected):
            rt.refresh_keys()
        self.assertEqual(rt.request(**self.args).status,503)

    def test_drain_before_close_and_no_reopen(self):
        rt=self.make()
        rt.refresh_keys()
        self.host.drain.side_effect=[False,True]
        self.assertFalse(rt.shutdown(timeout_ms=0))
        self.assertEqual(rt.state,'draining')
        self.service.close.assert_not_called()
        self.assertEqual(rt.request(**self.args).status,503)
        with self.assertRaises(self.runtime.PilotConfigRejected):
            rt.refresh_keys()
        self.assertTrue(rt.shutdown(timeout_ms=100))
        self.assertEqual(rt.state,'closed')
        self.assertTrue(rt.shutdown())
        self.service.close.assert_called_once()
        self.assertEqual(self.host.drain.call_count,2)

    def test_constructor_cleanup_and_terminal_close_failure(self):
        self.host_type.side_effect=RuntimeError('host failure')
        with self.assertRaises(self.runtime.PilotConfigRejected):
            self.make()
        self.service.close.assert_called_once()
        self.host_type.side_effect=None
        self.service.close.reset_mock()
        rt=self.make()
        self.service.close.side_effect=RuntimeError('close failure')
        self.assertFalse(rt.shutdown())
        self.assertEqual(rt.state,'close-failed')
        self.assertFalse(rt.shutdown())
        self.service.close.assert_called_once()


if __name__=='__main__':
    unittest.main()
