"""Offline regressions for the explicit staging Auth session lifecycle."""
import importlib.util
from pathlib import Path
import sys
import unittest
from unittest.mock import Mock

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / 'server'))


@unittest.skipUnless(importlib.util.find_spec('jwt') and importlib.util.find_spec('cryptography'),
                     'JWT dependencies required by PostgreSQL acceptance')
class AuthSessionReviewTests(unittest.TestCase):
    def setUp(self):
        import cloud_pilot_auth_session_review as review
        self.r = review
        self.ref = 'x'*20
        ids = ['00000000-0000-4000-8000-%012d' % i for i in range(1, 7)]
        user, org, foreign, allowed, denied, foreign_emp = ids
        self.fixture = dict(project_ref=self.ref, publishable_key='sb_publishable_'+'a'*32,
                            user_id=user, organization_id=org, role='supervisor',
                            membership_visible=True, allowed_employee_id=allowed,
                            denied_employee_id=denied, foreign_organization_id=foreign,
                            foreign_employee_id=foreign_emp)
        self.email = 'fixture@bingattban.com'
        self.account = dict(id=user, email=self.email, is_anonymous=False,
                            aud='authenticated', role='authenticated')
        self.claims = dict(sub=user, session_id=ids[5])
        self.verifier = Mock(return_value=self.claims)
        self.vfactory = Mock(return_value=self.verifier)
        self.source = Mock()
        self.fetch = Mock(side_effect=lambda host, path, **kwargs:
                          self.account if path == '/auth/v1/user' else [])
        self.read = Mock()
        self.send = Mock()

    def token(self, suffix):
        return (200, dict(access_token='abc.def.'+suffix, refresh_token='refresh-'+suffix,
                          expires_in=3600, token_type='bearer', user=dict(self.account)))

    def replies(self):
        return [self.token('one'), self.token('two'), (204, None),
                (400, {'code': 'refresh_token_not_found'})]

    def verify(self, replies=None):
        self.send.side_effect = self.replies() if replies is None else replies
        self.r.verify(self.fixture, self.ref, self.email, 'test-password',
                      send=self.send, fetch=self.fetch, read_review=self.read,
                      verifier_factory=self.vfactory, source_factory=self.source)

    def test_lifecycle_and_local_logout(self):
        self.verify()
        calls = self.send.call_args_list
        self.assertEqual([c.args[1] for c in calls],
                         [self.r.PASSWORD, self.r.REFRESH, self.r.LOGOUT, self.r.REFRESH])
        self.assertEqual(calls[2].kwargs['token'], 'abc.def.two')
        self.assertEqual(calls[3].kwargs['fields'], {'refresh_token': 'refresh-two'})
        self.assertEqual(self.read.call_count, 2)
        reads = [c for c in self.fetch.call_args_list if c.args[1].startswith('/rest/v1/')]
        self.assertEqual(len(reads), 4)
        self.assertEqual([c.kwargs['token'] for c in reads], ['abc.def.one']*2 + ['abc.def.two']*2)
        self.assertEqual([c.args[1].split('?')[0] for c in reads],
                         ['/rest/v1/at_memberships', '/rest/v1/at_employees']*2)
        self.assertTrue(all('limit=2' in c.args[1] for c in reads))
        self.assertTrue(all('organization_id=eq.' + self.fixture['organization_id'] in c.args[1]
                            for c in reads))

    def test_all_three_roles(self):
        for role in ('admin', 'super_admin'):
            self.fixture.update(role=role, denied_employee_id=None)
            self.verify()

    def test_wrong_project_rejected_before_network(self):
        self.fixture['project_ref'] = 'y'*20
        with self.assertRaises(Exception):
            self.verify()
        self.send.assert_not_called()
        self.vfactory.assert_not_called()

    def test_identity_mismatch_rejected(self):
        replies = self.replies()
        replies[0][1]['user']['email'] = 'other@bingattban.com'
        with self.assertRaises(Exception):
            self.verify(replies)
        self.read.assert_not_called()
        self.assertEqual(self.send.call_count, 1)

    def test_wrong_refresh_session_rejected_and_cleanup_once(self):
        self.verifier.side_effect = [self.claims, dict(self.claims, session_id=self.fixture['organization_id'])]
        with self.assertRaises(Exception):
            self.verify()
        self.assertEqual([c.args[1] for c in self.send.call_args_list],
                         [self.r.PASSWORD, self.r.REFRESH, self.r.LOGOUT])

    def test_unrotated_refresh_rejected(self):
        replies = self.replies()
        replies[1][1]['refresh_token'] = 'refresh-one'
        with self.assertRaises(Exception):
            self.verify(replies)
        self.assertEqual(self.send.call_count, 3)

    def test_failed_read_cleans_up_verified_session(self):
        self.read.side_effect = ValueError('fixture failure')
        with self.assertRaises(Exception):
            self.verify([self.token('one'), (204, None)])
        self.assertEqual(self.send.call_args_list[-1].args[1], self.r.LOGOUT)

    def test_failed_logout_is_not_retried(self):
        with self.assertRaises(Exception):
            self.verify([self.token('one'), self.token('two'), OSError('uncertain')])
        self.assertEqual(self.send.call_count, 3)

    def test_revoked_refresh_must_be_explicitly_denied(self):
        for reply in (self.token('three'), (400, {'code': 'unexpected'})):
            with self.subTest(reply=reply), self.assertRaises(Exception):
                self.verify([*self.replies()[:3], reply])

    def test_revoked_access_leak_fails_for_each_token_and_table(self):
        for index in range(4):
            with self.subTest(index=index):
                self.send.reset_mock()
                denied = [[] for _ in range(4)]
                denied[index] = [{'unexpected': 'row'}]
                self.fetch.side_effect = [self.account, self.account, *denied]
                with self.assertRaises(Exception):
                    self.verify()
                self.assertEqual(self.send.call_count, 4)

    def test_revoked_access_malformed_response_or_network_failure_fails(self):
        for reply in ({}, None, OSError('transport failure')):
            with self.subTest(reply=reply):
                self.send.reset_mock()
                self.fetch.side_effect = [self.account, self.account, reply]
                with self.assertRaises(Exception):
                    self.verify()
                self.assertEqual(self.send.call_count, 4)

    def test_revoked_access_expiry_is_not_database_denial(self):
        self.verifier.side_effect = [self.claims, self.claims, ValueError('expired')]
        with self.assertRaises(Exception):
            self.verify()
        self.assertEqual(self.fetch.call_count, 2)
        self.assertEqual(self.send.call_count, 4)

    def test_ineligible_fixture_rejected_before_network(self):
        self.fixture.update(membership_visible=False, allowed_employee_id=None)
        with self.assertRaises(Exception):
            self.verify()
        self.send.assert_not_called()


    def leave_verify(self, replies, *, confirm=True, restored=True):
        import cloud_pilot_auth_leave_review as leave
        self.ref = leave.PROJECT_REF
        self.fixture.update(project_ref=self.ref, organization_id=leave.ORG,
                            foreign_organization_id=leave.FOREIGN_ORG,
                            foreign_employee_id=leave.FOREIGN_EMPLOYEE,
                            allowed_employee_id=leave.CANDIDATES['PILOT-ALLOW'],
                            denied_employee_id=leave.CANDIDATES['PILOT-DENY'] if self.fixture['role'] == 'supervisor' else None)
        self.send.side_effect = replies
        leave.verify(self.fixture, self.ref, self.email, 'test-password',
                     confirm_leave=lambda: confirm, confirm_restored=lambda: restored,
                     send=self.send, fetch=self.fetch,
                     read_review=self.read, verifier_factory=self.vfactory,
                     source_factory=self.source)

    def test_leave_https_for_both_roles(self):
        import cloud_pilot_auth_leave_review as leave
        for role in ('supervisor', 'admin'):
            self.fixture['role'] = role
            # Admin can see both employees before leave; fixture specifies one.
            self.send.reset_mock()
            self.read.reset_mock()
            self.fetch.reset_mock()
            denial = (403, {'msg': leave.DENIAL})
            self.verifier.side_effect = [self.claims, dict(self.claims, session_id=self.fixture['user_id']),
                                         self.claims, self.claims]
            self.leave_verify([self.token('one'), denial, denial, (204, None), self.token('three'), (204, None)])
            self.assertEqual([c.args[1] for c in self.send.call_args_list],
                             [self.r.PASSWORD, self.r.REFRESH, self.r.PASSWORD, self.r.LOGOUT,
                              self.r.PASSWORD, self.r.LOGOUT])
            observations = [c.args[0] for c in self.read.call_args_list]
            self.assertEqual([f['membership_visible'] for f in observations],
                             [True, False, False, False, True])
            self.assertEqual({f['denied_employee_id'] for f in observations[1:4]},
                             {leave.CANDIDATES['PILOT-ALLOW'], leave.CANDIDATES['PILOT-DENY'],
                              leave.SUPERVISOR_EMPLOYEE})
            self.assertEqual(self.send.call_args_list[-1].kwargs['token'], 'abc.def.three')
            reads = [c for c in self.fetch.call_args_list if c.args[1].startswith('/rest/v1/')]
            self.assertEqual([c.args[1].split('?')[0] for c in reads],
                             ['/rest/v1/at_memberships', '/rest/v1/at_employees'])
            self.assertTrue(all(c.kwargs['token'] == 'abc.def.one' for c in reads))

    def test_leave_restoration_rejects_old_session_visibility(self):
        import cloud_pilot_auth_leave_review as leave
        denial = (403, {'msg': leave.DENIAL})
        for rows in ([{'unexpected': 'membership'}], [], OSError('transport failure')):
            with self.subTest(rows=rows):
                self.send.reset_mock()
                self.fetch.reset_mock()
                self.verifier.side_effect = [
                    self.claims, dict(self.claims, session_id=self.fixture['user_id']),
                    self.claims, self.claims,
                ]
                # An empty membership followed by a visible employee also fails.
                self.fetch.side_effect = [self.account, self.account, rows,
                                          [{'unexpected': 'employee'}]]
                with self.assertRaises(Exception):
                    self.leave_verify([self.token('one'), denial, denial, (204, None),
                                       self.token('three'), (204, None)])
                self.assertEqual([c.args[1] for c in self.send.call_args_list],
                                 [self.r.PASSWORD, self.r.REFRESH, self.r.PASSWORD,
                                  self.r.LOGOUT, self.r.PASSWORD, self.r.LOGOUT])
                self.assertEqual(self.send.call_args_list[-1].kwargs['token'], 'abc.def.three')

    def test_leave_restoration_expired_old_token_is_not_denial_evidence(self):
        import cloud_pilot_auth_leave_review as leave
        denial = (403, {'msg': leave.DENIAL})
        self.verifier.side_effect = [
            self.claims, dict(self.claims, session_id=self.fixture['user_id']),
            ValueError('expired'),
        ]
        with self.assertRaises(Exception):
            self.leave_verify([self.token('one'), denial, denial, (204, None),
                               self.token('three'), (204, None)])
        self.assertEqual(self.fetch.call_count, 2)
        self.assertEqual(self.send.call_args_list[-1].kwargs['token'], 'abc.def.three')
        self.assertEqual(self.send.call_count, 6)

    def test_leave_https_generic_error_not_success(self):
        with self.assertRaises(Exception):
            self.leave_verify([self.token('one'), (403, {'msg': 'wrong password'}), (204, None)])
        self.assertEqual(self.send.call_args_list[-1].args[1], self.r.LOGOUT)

    def test_leave_https_unexpected_refresh_cleans_verified_session(self):
        with self.assertRaises(Exception):
            self.leave_verify([self.token('one'), self.token('two'), (204, None)])
        self.assertEqual(self.send.call_args_list[-1].kwargs['token'], 'abc.def.two')

    def test_leave_https_cancelled_operator_step(self):
        with self.assertRaises(Exception):
            self.leave_verify([self.token('one'), (204, None)], confirm=False)
        self.assertEqual([c.args[1] for c in self.send.call_args_list],
                         [self.r.PASSWORD, self.r.LOGOUT])


    def test_leave_https_cancelled_restoration_does_not_relogin(self):
        import cloud_pilot_auth_leave_review as leave
        denial = (403, {'msg': leave.DENIAL})
        with self.assertRaises(Exception):
            self.leave_verify([self.token('one'), denial, denial, (204, None)], restored=False)
        self.assertEqual([c.args[1] for c in self.send.call_args_list],
                         [self.r.PASSWORD, self.r.REFRESH, self.r.PASSWORD, self.r.LOGOUT])

    def test_leave_https_restored_login_must_succeed(self):
        import cloud_pilot_auth_leave_review as leave
        denial = (403, {'msg': leave.DENIAL})
        with self.assertRaises(Exception):
            self.leave_verify([self.token('one'), denial, denial, (204, None), denial])
        self.assertEqual(self.send.call_count, 5)

    def test_leave_https_failed_cleanup_prevents_restored_login(self):
        import cloud_pilot_auth_leave_review as leave
        denial = (403, {'msg': leave.DENIAL})
        with self.assertRaises(Exception):
            self.leave_verify([self.token('one'), denial, denial, (403, {})])
        self.assertEqual(self.send.call_count, 4)

    def test_leave_https_any_primary_employee_leak_prevents_acceptance(self):
        self.read.side_effect = [None, None, ValueError('unexpected visibility')]
        with self.assertRaises(Exception):
            self.leave_verify([self.token('one'), (204, None)])
        self.assertEqual([c.args[1] for c in self.send.call_args_list],
                         [self.r.PASSWORD, self.r.LOGOUT])


if __name__ == '__main__':
    unittest.main()
