"""Staging preparation tests: no actual network, database or user data."""
import hashlib
import importlib.util
import json
from pathlib import Path
import shutil
import sys
import tempfile
import unittest
from unittest.mock import patch

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / 'server'))
import prepare_cloud_staging as staging
from schema_setup_plan import LOCK


class StagingPreparation(unittest.TestCase):
    def test_export_only_reviewed_sql_in_order(self):
        with tempfile.TemporaryDirectory() as tmp:
            target = Path(tmp) / 'review'
            result = staging.prepare(target)
            self.assertEqual(len(result['files']), 11)
            self.assertFalse(result['deployment_authorized'])
            self.assertFalse(result['fixtures_exported'])
            self.assertEqual(json.loads((target / 'manifest.json').read_text()), result)
            for order, ((suffix, digest, _), entry) in enumerate(zip(LOCK, result['files']), 1):
                self.assertEqual(entry, {'order': order, 'file': f'{order:02d}_schema{suffix}.sql', 'sha256': digest})
                self.assertEqual(hashlib.sha256((target / entry['file']).read_bytes()).hexdigest(), digest)
            self.assertEqual({p.name for p in target.iterdir()}, {e['file'] for e in result['files']} | {'manifest.json'})
            self.assertEqual(target.stat().st_mode & 0o777, 0o700)
            self.assertTrue(all(p.stat().st_mode & 0o777 == 0o600 for p in target.iterdir()))
            with self.assertRaises(FileExistsError):
                staging.prepare(target)
            self.assertEqual(json.loads((target / 'manifest.json').read_text()), result)

    def test_tampered_schema_and_fixture_block_export(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            for name in ('schema.sql', 'test_schema.sql'):
                source = root / 'source' / name.split('.')[0] / 'server'
                source.mkdir(parents=True)
                for path in (ROOT / 'server').glob('*.sql'):
                    shutil.copyfile(path, source / path.name)
                with (source / name).open('ab') as stream:
                    stream.write(b'\n-- changed')
                target = root / 'output'
                with self.assertRaises(RuntimeError):
                    staging.prepare(target, source=source)
                self.assertFalse(target.exists())

    def test_reject_relative_inside_source_and_invalid_reference(self):
        for path in (Path('relative'), ROOT / 'uncreated-staging-output'):
            with self.assertRaises(ValueError):
                staging.prepare(path)
        for ref in ('https://example.com', 'x'*19, 'A'*20, 'x'*20+'/path', None):
            with self.assertRaises(ValueError):
                staging.probe_auth_keys(ref)

    def test_failed_probe_does_not_export_or_authorize(self):
        with tempfile.TemporaryDirectory() as tmp:
            out = Path(tmp) / 'out'
            with patch.object(staging, 'probe_auth_keys', side_effect=ValueError('private response')):
                self.assertEqual(staging.main(['--output', str(out), '--staging-project-ref', 'x'*20]), 1)
            self.assertFalse(out.exists())

    @unittest.skipUnless(importlib.util.find_spec('jwt') and importlib.util.find_spec('cryptography'),
                         'real verifier dependencies installed in PostgreSQL gate')
    def test_public_key_probe_uses_exact_issuer_and_real_verifier(self):
        import base64
        from cryptography.hazmat.primitives.asymmetric import ec
        from jwt_verifier import TokenRejected
        numbers = ec.generate_private_key(ec.SECP256R1()).public_key().public_numbers()
        def b64(value):
            return base64.urlsafe_b64encode(value.to_bytes(32, 'big')).decode().rstrip('=')
        key = {'kty': 'EC', 'kid': 'fixture', 'alg': 'ES256', 'crv': 'P-256',
               'x': b64(numbers.x), 'y': b64(numbers.y)}
        issuer = 'https://' + 'x'*20 + '.supabase.co/auth/v1'
        def factory(body):
            def create(actual, *, timeout_seconds):
                self.assertEqual(actual, issuer)
                self.assertEqual(timeout_seconds, 8)
                def read(url):
                    self.assertEqual(url, issuer + '/.well-known/jwks.json')
                    return body
                return read
            return create
        self.assertTrue(staging.probe_auth_keys('x'*20, source_factory=factory(json.dumps({'keys': [key]}).encode())))
        for bad in (b'{"keys":[]}', b'{"keys":[],"keys":[]}', json.dumps({'keys': [dict(key, alg='HS256')]}).encode()):
            with self.assertRaises(TokenRejected):
                staging.probe_auth_keys('x'*20, source_factory=factory(bad))


if __name__ == '__main__':
    unittest.main()
