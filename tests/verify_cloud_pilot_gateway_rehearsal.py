"""Offline contract for the review-only replacement staging rehearsal."""
from pathlib import Path
import subprocess
import sys
import unittest

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / 'server'))
from cloud_pilot_gateway_rehearsal import PROJECT_REF, TARGET_GUARD, rehearsal_sql
from pilot_execution_candidate import candidate_statements


class GatewayRehearsal(unittest.TestCase):
    def test_exact_target_and_rollback_only(self):
        sql = rehearsal_sql(PROJECT_REF)
        self.assertEqual(PROJECT_REF, 'mdsgceocupnlqawyfael')
        self.assertTrue(sql.endswith('\nrollback;\n'))
        self.assertNotRegex(sql, r'(?im)^\\s*commit\\s*;')
        self.assertIn(TARGET_GUARD.strip(), sql)
        last = sql.index(TARGET_GUARD.strip())
        for statement in candidate_statements(managed_auth=True):
            current = sql.index(statement.strip().rstrip(';')+';', last)
            self.assertGreater(current, last)
            last = current
        self.assertGreater(sql.index('rollback;', last), last)

    def test_reject_other_targets_and_missing_confirmation(self):
        for ref in ('', 'bnrukkwolqxunaunuvfq', 'other-project', None):
            with self.assertRaises(ValueError):
                rehearsal_sql(ref)
        script = ROOT / 'server/cloud_pilot_gateway_rehearsal.py'
        for args in ([], ['--staging-project-ref', PROJECT_REF],
                     ['--staging-project-ref', 'other', '--confirm-rollback-only']):
            result = subprocess.run([sys.executable, str(script), *args], capture_output=True)
            self.assertNotEqual(result.returncode, 0)
            self.assertEqual(result.stdout, b'')

    def test_guard_checks_synthetic_scope(self):
        for required in ('auth.users', 'public.at_memberships', 'pg_catalog.pg_roles',
                         'PILOT-ALLOW', 'PILOT-DENY', 'PILOT-SUP', 'PILOT-FOREIGN',
                         'replacement staging fixture rejected'):
            self.assertIn(required, TARGET_GUARD)


if __name__ == '__main__':
    unittest.main()
