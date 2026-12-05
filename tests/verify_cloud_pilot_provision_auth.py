"""Synthetic Auth operator workflow; all transport calls are mocked."""
from pathlib import Path
import sys
import unittest
from unittest.mock import patch
import uuid

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / 'server'))
import cloud_pilot_provision_auth as p

KEY = 'sb_secret_' + 'x' * 24
PASSWORDS = {email: 'MockOnly!Password' + str(i) for i, email in enumerate(p.EMAILS)}


def row(email, **overrides):
    value = {'email': email, 'id': str(uuid.UUID(int=p.EMAILS.index(email) + 1)),
             'role': 'authenticated', 'aud': 'authenticated',
             'email_confirmed_at': '2026-12-05T00:00:00Z',
             'is_anonymous': False}
    value.update(overrides)
    return value


class MockAdmin:
    def __init__(self, users=()):
        self.users = list(users)
        self.calls = []
        self.fail_email = None

    def __call__(self, method, path, *, key, fields=None):
        self.calls.append((method, path))
        assert key == KEY
        if method == 'GET':
            assert path == p.LIST and fields is None
            return {'users': list(self.users)}
        assert method == 'POST' and path == p.CREATE
        assert fields == {'email': fields['email'], 'password': PASSWORDS[fields['email']], 'email_confirm': True}
        if fields['email'] == self.fail_email:
            raise p.ProvisionRejected('injected failure')
        created = row(fields['email'])
        self.users.append(created)
        return created


class SyntheticAuthProvision(unittest.TestCase):
    def test_new_staging_target_only(self):
        self.assertEqual(p.PROJECT_REF, 'mdsgceocupnlqawyfael')
        self.assertEqual(p.HOST, 'mdsgceocupnlqawyfael.supabase.co')

    def test_create_exact_three_and_verify_inventory(self):
        service = MockAdmin()
        self.assertEqual(p.provision(KEY, PASSWORDS.__getitem__, send=service), 3)
        self.assertEqual(service.calls, [('GET', p.LIST)] + [('POST', p.CREATE)] * 3 + [('GET', p.LIST)])
        self.assertEqual(set(p.inventory({'users': service.users})), set(p.EMAILS))

    def test_resume_only_missing_and_never_modify_existing(self):
        service = MockAdmin([row(p.EMAILS[0])])
        requested = []
        def password(email):
            requested.append(email)
            return PASSWORDS[email]
        self.assertEqual(p.provision(KEY, password, send=service), 2)
        self.assertEqual(requested, list(p.EMAILS[1:]))
        self.assertEqual(p.provision(KEY, lambda _: self.fail('unexpected password prompt'), send=service), 0)

    def test_reject_unexpected_or_invalid_inventory_before_creating(self):
        good = row(p.EMAILS[0])
        for bad in ([dict(good, email='unrelated@example.com')], [good, good],
                    [dict(good, is_anonymous=True)], [dict(good, email_confirmed_at=None)],
                    [dict(good, role='service_role')], [dict(good, banned_until='2027-01-01')],
                    [dict(good, id=str(uuid.UUID(int=0)))],
                    [good, dict(row(p.EMAILS[1]), id=good['id'])],
                    [good] * 4):
            with self.subTest(bad=bad):
                service = MockAdmin(bad)
                with self.assertRaises(p.ProvisionRejected):
                    p.provision(KEY, lambda _: self.fail('unexpected prompt'), send=service)
                self.assertEqual(service.calls, [('GET', p.LIST)])

    def test_weak_duplicate_or_public_key_fail_before_create(self):
        for passwords in (lambda _: 'weak', lambda _: 'Same!Password1234',
                          lambda _: 'NonAscii!Password123é'):
            service = MockAdmin()
            with self.assertRaises(p.ProvisionRejected):
                p.provision(KEY, passwords, send=service)
            self.assertEqual(service.calls, [('GET', p.LIST)])
        service = MockAdmin()
        with self.assertRaises(p.ProvisionRejected):
            p.provision('sb_publishable_' + 'x' * 24, PASSWORDS.__getitem__, send=service)
        self.assertEqual(service.calls, [])

    def test_partial_failure_stops_no_retries_or_deletes_and_can_resume(self):
        service = MockAdmin()
        service.fail_email = p.EMAILS[1]
        with self.assertRaises(p.ProvisionRejected):
            p.provision(KEY, PASSWORDS.__getitem__, send=service)
        self.assertEqual(service.calls, [('GET', p.LIST), ('POST', p.CREATE), ('POST', p.CREATE)])
        self.assertEqual(len(service.users), 1)
        service.fail_email = None
        self.assertEqual(p.provision(KEY, PASSWORDS.__getitem__, send=service), 2)

    def test_unexpected_final_inventory_blocks_success(self):
        service = MockAdmin()
        def send(method, path, **kwargs):
            value = service(method, path, **kwargs)
            if method == 'GET' and len(service.users) == 3:
                return {'users': service.users[:-1]}
            return value
        with self.assertRaises(p.ProvisionRejected):
            p.provision(KEY, PASSWORDS.__getitem__, send=send)

    def test_network_boundary_refuses_unsafe_input_before_connection(self):
        with patch.object(p.http.client, 'HTTPSConnection') as conn:
            for method, path, fields in [
                ('DELETE', p.CREATE, None), ('POST', '/auth/v1/signup', None),
                ('GET', 'https://example.com', None), ('GET', p.LIST, {}),
                ('POST', p.CREATE, {'email': 'other@example.com', 'password': PASSWORDS[p.EMAILS[0]], 'email_confirm': True}),
                ('POST', p.CREATE, {'email': p.EMAILS[0], 'password': PASSWORDS[p.EMAILS[0]], 'email_confirm': False})]:
                with self.assertRaises(p.ProvisionRejected):
                    p.request(method, path, key=KEY, fields=fields)
            with patch.dict(p.os.environ, {'SSLKEYLOGFILE': 'test'}):
                with self.assertRaises(p.ProvisionRejected):
                    p.request('GET', p.LIST, key=KEY)
            conn.assert_not_called()


if __name__ == '__main__':
    unittest.main()
