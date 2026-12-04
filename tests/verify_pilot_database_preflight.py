"""Offline regression tests for the explicit staging preflight composition."""
import contextlib
import importlib.util
import io
from pathlib import Path
import sys
import unittest
from unittest.mock import Mock, patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / 'server'))


@unittest.skipUnless(importlib.util.find_spec('jwt') and importlib.util.find_spec('cryptography'),
                     'JWT dependencies required by PostgreSQL acceptance')
class DatabasePreflightTests(unittest.TestCase):
    def setUp(self):
        import cloud_pilot_database_preflight as preflight
        self.p = preflight
        self.ref = 'x' * 20
        self.directory = '/reviewed/private'
        self.provider = Mock(return_value=Mock())
        self.config = {'project_ref': self.ref}
        self.plan = {'ca_sha256': 'a' * 64}
        self.approval = object()
        self.password = Mock()
        self.factory = Mock()
        self.mocks = {}
        for name, value in (
            ('check_launch', None), ('check_environment', None),
            ('load_local', (self.config, self.plan, object())),
            ('read_approval', self.approval), ('password_provider', self.password),
            ('PilotConnectionFactory', self.factory), ('review_connection', None),
        ):
            patcher = patch.object(self.p, name, return_value=value)
            self.mocks[name] = patcher.start()
            self.addCleanup(patcher.stop)

    def verify(self):
        return self.p.verify(self.directory, self.ref, connector_provider=self.provider)

    def test_uses_existing_reviewed_factory_and_gate(self):
        self.verify()
        self.mocks['check_launch'].assert_called_once_with(self.directory, self.ref)
        self.mocks['PilotConnectionFactory'].assert_called_once_with(
            trusted_project_ref=self.ref, state_directory=self.directory,
            ca_sha256=self.plan['ca_sha256'], password_provider=self.password,
            connector=self.provider.return_value)
        self.mocks['review_connection'].assert_called_once_with(
            self.factory, approval=self.approval, project_ref=self.ref)
        self.password.assert_not_called()

    def test_wrong_project_rejects_before_driver(self):
        self.config['project_ref'] = 'y' * 20
        with self.assertRaises(Exception):
            self.verify()
        self.provider.assert_not_called()
        self.mocks['review_connection'].assert_not_called()

    def test_local_failure_rejects_before_driver(self):
        for name in ('check_launch', 'check_environment', 'load_local', 'read_approval'):
            with self.subTest(name=name):
                self.mocks[name].side_effect = ValueError('private detail')
                with self.assertRaises(Exception):
                    self.verify()
                self.mocks[name].side_effect = None
        self.provider.assert_not_called()

    def args(self):
        return ['--private-directory', self.directory, '--staging-project-ref', self.ref]

    def test_confirmation_required(self):
        with contextlib.redirect_stderr(io.StringIO()), self.assertRaises(SystemExit):
            self.p.main(self.args(), connector_provider=self.provider)
        self.provider.assert_not_called()

    def test_failure_redacted(self):
        self.mocks['review_connection'].side_effect = RuntimeError('SECRET_FIXTURE')
        output = io.StringIO()
        with contextlib.redirect_stdout(output):
            result = self.p.main(self.args() + ['--confirm-live-read-only'],
                                 connector_provider=self.provider)
        self.assertEqual(result, 1)
        self.assertEqual(output.getvalue().strip(), 'PILOT_DATABASE_PREFLIGHT_REJECTED')

    def test_success_is_not_deployment_acceptance(self):
        output = io.StringIO()
        with contextlib.redirect_stdout(output):
            result = self.p.main(self.args() + ['--confirm-live-read-only'],
                                 connector_provider=self.provider)
        self.assertEqual(result, 0)
        self.assertIn('AUTH_ANDROID_AND_DEPLOYMENT_NOT_VERIFIED', output.getvalue())


if __name__ == '__main__':
    unittest.main()
