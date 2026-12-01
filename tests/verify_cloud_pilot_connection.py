"""Offline tests; connector and credentials are synthetic, no remote operations."""
import hashlib
import importlib.util
import os
from pathlib import Path
import sys
import tempfile
import unittest
from unittest.mock import MagicMock, Mock, patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / 'server'))


@unittest.skipUnless(importlib.util.find_spec('jwt') and importlib.util.find_spec('cryptography'),
                     'JWT dependencies required by the PostgreSQL acceptance gate')
class PilotConnectionTests(unittest.TestCase):
    def setUp(self):
        from datetime import datetime, timedelta, timezone
        from cryptography import x509
        from cryptography.hazmat.primitives import hashes, serialization
        from cryptography.hazmat.primitives.asymmetric import rsa
        from cryptography.x509.oid import NameOID
        import cloud_pilot_connection as pilot
        from cloud_pilot_plan import ROLE, ROLE_SCREEN_SQL
        self.pilot, self.role, self.role_sql = pilot, ROLE, ROLE_SCREEN_SQL
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.directory = Path(tmp.name)
        key = rsa.generate_private_key(public_exponent=65537, key_size=2048)
        name = x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, 'Synthetic connection test CA')])
        now = datetime.now(timezone.utc)
        cert = (x509.CertificateBuilder().subject_name(name).issuer_name(name)
                .public_key(key.public_key()).serial_number(x509.random_serial_number())
                .not_valid_before(now - timedelta(days=1)).not_valid_after(now + timedelta(days=1))
                .add_extension(x509.BasicConstraints(ca=True, path_length=None), critical=True)
                .sign(key, hashes.SHA256()))
        self.data = cert.public_bytes(serialization.Encoding.PEM)
        self.ca = self.directory / 'postgres-root.crt'
        self.ca.write_bytes(self.data)
        self.ca.chmod(0o600)
        self.digest = hashlib.sha256(self.data).hexdigest()
        env = patch.dict(os.environ, {k:v for k,v in os.environ.items()
                                     if not k.upper().startswith('PG') and k.upper() not in
                                     ('SSL_CERT_FILE','SSL_CERT_DIR','SSLKEYLOGFILE','OPENSSL_CONF',
                                      'OPENSSL_MODULES','OPENSSL_CONF_INCLUDE')}, clear=True)
        env.start()
        self.addCleanup(env.stop)
        self.password = Mock(return_value='synthetic-only-password')
        self.connection = MagicMock(autocommit=False, closed=False)
        self.cursor = self.connection.cursor.return_value.__enter__.return_value
        self.cursor.fetchone.side_effect = [(True,'TLSv1.3'), None, (ROLE,True,True,True,True,True,True), None]
        self.connector = Mock(return_value=self.connection)

    def factory(self):
        return self.pilot.PilotConnectionFactory(trusted_project_ref='x'*20,
            state_directory=str(self.directory), ca_sha256=self.digest,
            password_provider=self.password, connector=self.connector)

    def test_construction_is_offline_and_connection_exact(self):
        factory = self.factory()
        self.password.assert_not_called()
        self.connector.assert_not_called()
        paths = []
        def connect(**kwargs):
            self.assertEqual(kwargs['host'], 'db.'+'x'*20+'.supabase.co')
            self.assertEqual(kwargs['port'], 5432)
            self.assertEqual(kwargs['user'], self.role)
            self.assertEqual(kwargs['sslmode'], 'verify-full')
            self.assertEqual(kwargs['ssl_min_protocol_version'], 'TLSv1.2')
            self.assertEqual(kwargs['password'], 'synthetic-only-password')
            self.assertIs(kwargs['autocommit'], False)
            ca = Path(kwargs['sslrootcert'])
            self.assertEqual(ca.read_bytes(), self.data)
            self.assertNotEqual(ca, self.ca)
            paths.append(ca)
            return self.connection
        self.connector.side_effect = connect
        self.assertIs(factory(), self.connection)
        self.assertFalse(paths[0].exists())
        self.connection.cursor.return_value.__enter__.assert_called_once_with()
        self.connection.cursor.return_value.__exit__.assert_called_once_with(None, None, None)
        self.connection.rollback.assert_called_once()
        self.connection.close.assert_not_called()
        self.connection.commit.assert_not_called()
        self.assertEqual(self.cursor.execute.call_args_list[0].args,(self.pilot.TLS_SQL,))
        self.assertEqual(self.cursor.execute.call_args_list[1].args,(self.role_sql,(self.role,)))

    def test_changed_ca_and_inherited_pg_block_before_connect(self):
        factory = self.factory()
        self.ca.write_bytes(self.data+b'changed')
        with self.assertRaises(self.pilot.PilotConfigRejected):
            factory()
        self.ca.write_bytes(self.data)
        with patch.dict(os.environ, {'PGHOST':'untrusted.invalid'}):
            with self.assertRaises(self.pilot.PilotConfigRejected):
                factory()
        self.connector.assert_not_called()
        self.password.assert_not_called()

    def test_invalid_password_blocks_connection(self):
        factory = self.factory()
        self.password.return_value = ''
        with self.assertRaises(self.pilot.PilotConfigRejected):
            factory()
        self.connector.assert_not_called()

    def test_non_tls_or_unsafe_role_closes_and_rolls_back(self):
        factory = self.factory()
        for rows in ([(False,None)], [(True,'TLSv1.1')],
                     [(True,'TLSv1.3'),None,(self.role,True,False,True,True,True,True)]):
            with self.subTest(rows=rows):
                self.cursor.fetchone.side_effect = rows
                self.connection.reset_mock()
                with self.assertRaisesRegex(self.pilot.PilotConfigRejected, '^cloud pilot connection rejected$'):
                    factory()
                self.connection.rollback.assert_called_once()
                self.connection.close.assert_called_once()
                self.connection.commit.assert_not_called()

    def test_connection_error_is_opaque_and_not_retried(self):
        factory = self.factory()
        self.connector.side_effect = RuntimeError('private password')
        with self.assertRaisesRegex(self.pilot.PilotConfigRejected, '^cloud pilot connection rejected$'):
            factory()
        self.connector.assert_called_once()
        self.assertEqual(list(self.directory.iterdir()),[self.ca])


if __name__ == '__main__':
    unittest.main()
