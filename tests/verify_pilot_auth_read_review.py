"""Offline regression tests for the read-only synthetic Auth/RLS probe."""
import importlib.util
from pathlib import Path
import sys
import unittest
from unittest.mock import Mock

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / 'server'))


@unittest.skipUnless(importlib.util.find_spec('jwt') and importlib.util.find_spec('cryptography'),
                     'JWT dependencies required by PostgreSQL acceptance')
class AuthReadReviewTests(unittest.TestCase):
    def setUp(self):
        import cloud_pilot_auth_read_review as review
        self.r = review
        self.ref = 'x' * 20
        self.user = '00000000-0000-4000-8000-000000000001'
        self.org = '00000000-0000-4000-8000-000000000002'
        self.foreign = '00000000-0000-4000-8000-000000000003'
        self.allowed = '00000000-0000-4000-8000-000000000004'
        self.denied = '00000000-0000-4000-8000-000000000005'
        self.foreign_emp = '00000000-0000-4000-8000-000000000006'
        self.fixture = dict(project_ref=self.ref, publishable_key='sb_publishable_' + 'a'*32,
                            user_id=self.user, organization_id=self.org, role='supervisor',
                            membership_visible=True, allowed_employee_id=self.allowed,
                            denied_employee_id=self.denied, foreign_organization_id=self.foreign,
                            foreign_employee_id=self.foreign_emp)
        self.verifier = Mock(return_value={'sub': self.user})
        self.vfactory = Mock(return_value=self.verifier)
        self.source = Mock()
        self.fetch = Mock()

    def replies(self):
        f = self.fixture
        result = [{'id': self.user, 'is_anonymous': False},
                  [{'organization_id': self.org, 'user_id': self.user,
                    'role': f['role'], 'active': True}] if f['membership_visible'] else [], []]
        if f['allowed_employee_id']:
            result.append([{'organization_id': self.org, 'id': self.allowed}])
        if f['denied_employee_id']:
            result.append([])
        return result + [[]]

    def verify(self, replies=None):
        self.fetch.side_effect = self.replies() if replies is None else replies
        self.r.verify(self.fixture, self.ref, 'abc.def.ghi', fetch=self.fetch,
                      verifier_factory=self.vfactory, source_factory=self.source)

    def test_supervisor_scope_and_foreign_isolation(self):
        self.verify()
        self.assertEqual(self.fetch.call_count, 6)
        self.assertEqual(self.verifier.call_count, 2)
        for args, kwargs in self.fetch.call_args_list:
            self.assertEqual(args[0], self.ref + '.supabase.co')
            self.assertEqual(kwargs['token'], 'abc.def.ghi')
        self.assertIn('at_employees?', self.fetch.call_args_list[-1].args[1])

    def test_admin_and_super_admin(self):
        for role in ('admin', 'super_admin'):
            with self.subTest(role=role):
                self.fixture.update(role=role, denied_employee_id=None)
                self.verify()

    def test_ineligible_membership_and_employee_denied(self):
        self.fixture.update(membership_visible=False, allowed_employee_id=None)
        self.verify()

    def test_reject_wrong_project_before_network(self):
        self.fixture['project_ref'] = 'y'*20
        with self.assertRaises(Exception):
            self.verify()
        self.vfactory.assert_not_called()
        self.fetch.assert_not_called()

    def test_reject_wrong_identity_before_rest(self):
        self.verifier.return_value = {'sub': self.foreign}
        with self.assertRaises(Exception):
            self.verify()
        self.fetch.assert_not_called()

    def test_reject_role_mismatch(self):
        replies = self.replies()
        replies[1][0]['role'] = 'admin'
        with self.assertRaises(Exception):
            self.verify(replies)

    def test_reject_leaked_out_of_scope_and_foreign_employee(self):
        for index in (4, 5):
            replies = self.replies()
            replies[index] = [{'organization_id': self.org, 'id': self.denied}]
            with self.subTest(index=index), self.assertRaises(Exception):
                self.verify(replies)

    def test_reject_lost_expected_access(self):
        replies = self.replies()
        replies[3] = []
        with self.assertRaises(Exception):
            self.verify(replies)

    def test_reject_secret_key_and_missing_negative_fixture(self):
        for changes in ({'publishable_key': 'sb_secret_test'}, {'denied_employee_id': None}):
            original = dict(self.fixture)
            self.fixture.update(changes)
            with self.subTest(changes=changes), self.assertRaises(Exception):
                self.verify()
            self.fixture = original
        self.fetch.assert_not_called()


if __name__ == '__main__':
    unittest.main()
