import os
from pathlib import Path
import tempfile
import unittest
from unittest.mock import MagicMock, patch
import run_fence_gateway_integration as live
import run_cloud_sql_checks as runner

ROOT = Path(__file__).resolve().parents[1]

class GatewayIntegrationGateTests(unittest.TestCase):
    def test_private_socket_guard(self):
        for path in ('/var/run/postgresql', '/tmp/socket', 'localhost', 'postgresql://production/db'):
            with self.assertRaises(RuntimeError): live.private_socket(path)
        with tempfile.TemporaryDirectory(prefix='altamam-pg-',dir='/tmp') as tmp:
            root=Path(tmp); socket=root/'socket'; socket.mkdir(mode=0o700)
            with self.assertRaises(RuntimeError): live.private_socket(str(socket))
            (root/'data').mkdir(); (root/'data'/'PG_VERSION').write_text('15')
            self.assertEqual(live.private_socket(str(socket)),socket)
            socket.chmod(0o755)
            with self.assertRaises(RuntimeError): live.private_socket(str(socket))

    def test_commit_probe_requires_real_error(self):
        conn=MagicMock()
        error=type('ConstraintViolation',(Exception,),{'sqlstate':'23505'})('duplicate')
        conn.commit.side_effect=error
        probe=live.DeferredCommitFailure(conn)
        with self.assertRaises(type(error)): probe.commit()
        self.assertEqual(probe.commit_sqlstate,'23505')
        calls=conn.cursor.return_value.__enter__.return_value.execute.call_args_list
        self.assertIn('deferrable initially deferred',calls[0].args[0])
        conn.commit.side_effect=None
        with self.assertRaises(AssertionError): live.DeferredCommitFailure(conn).commit()

    def test_transaction_policy_probe_requires_actual_values(self):
        conn=MagicMock()
        cursor=conn.cursor.return_value.__enter__.return_value
        probe=live.TransactionPolicyProbe(conn)
        cursor.fetchone.side_effect=[('on',5000,15000,15000),('off',0,0,0)]
        probe.commit()
        self.assertTrue(probe.checked)
        self.assertEqual(conn.commit.call_count,2)
        conn.rollback.assert_called_once()
        for invalid in [('off',5000,15000,15000),('on',0,15000,15000)]:
            conn=MagicMock()
            cursor=conn.cursor.return_value.__enter__.return_value
            probe=live.TransactionPolicyProbe(conn)
            cursor.fetchone.return_value=invalid
            with self.assertRaisesRegex(RuntimeError,'transaction-local settings'): probe.commit()
            self.assertFalse(probe.checked)
            self.assertEqual(conn.commit.call_count,1)

    def test_required_gateway_driver_fails_closed(self):
        with patch.object(runner,'find_bins',return_value={}), patch.object(os,'geteuid',return_value=1000), patch.object(runner.importlib.util,'find_spec',return_value=None):
            with self.assertRaisesRegex(RuntimeError,'requires psycopg'): runner.run_checks(with_gateway=True)

    def test_gateway_is_invoked_after_schema_with_clean_environment(self):
        source=(ROOT/'tests/run_cloud_sql_checks.py').read_text()
        self.assertLess(source.index("sql('-f', ROOT / 'tests' / 'receipt_upgrade_preflight.sql')"),source.index("str(ROOT / 'tests' / 'run_fence_gateway_integration.py')"))
        self.assertIn('env=env, check=True, timeout=180',source)
        self.assertIn('NOT RUN: real gateway integration',source)
        self.assertIn('--with-gateway',source)

if __name__=='__main__': unittest.main()
