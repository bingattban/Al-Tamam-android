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


class BoundGatewayRehearsal(unittest.TestCase):
    def test_exact_candidate_and_rollback_only(self):
        from cloud_pilot_bound_gateway_rehearsal import rehearsal_sql as bound_sql, bound_guard, POSTFLIGHT
        sql = bound_sql(PROJECT_REF)
        self.assertTrue(sql.endswith('\nrollback;\n'))
        self.assertNotRegex(sql, r'(?im)^\s*commit\s*;')
        self.assertIn('set transaction isolation level serializable;', sql)
        last = sql.index(bound_guard())
        for statement in candidate_statements(managed_auth=True):
            last = sql.index(statement.strip().rstrip(';')+';', last+1)
        self.assertGreater(sql.index(POSTFLIGHT.strip(), last), last)
        self.assertGreater(sql.index('BOUND_GATEWAY_REHEARSAL_PASS_ROLLBACK_ONLY', last), last)
        for ref in ('', 'other-project', None):
            with self.assertRaises(ValueError):
                bound_sql(ref)

    def test_cli_requires_confirmation_and_exact_project(self):
        script = ROOT / 'server/cloud_pilot_bound_gateway_rehearsal.py'
        for args in ([], ['--staging-project-ref', PROJECT_REF],
                     ['--staging-project-ref', 'other', '--confirm-rollback-only']):
            result = subprocess.run([sys.executable, str(script), *args], capture_output=True)
            self.assertNotEqual(result.returncode, 0)
            self.assertEqual(result.stdout, b'')
        result = subprocess.run([sys.executable, str(script), '--staging-project-ref',
                                 PROJECT_REF, '--confirm-rollback-only'], capture_output=True, check=True)
        from cloud_pilot_bound_gateway_rehearsal import rehearsal_sql as bound_sql
        self.assertEqual(result.stdout.decode('utf-8'), bound_sql(PROJECT_REF))


class DisabledGatewayInstallPlan(unittest.TestCase):
    def test_explicit_disabled_candidate_only(self):
        from cloud_pilot_disabled_gateway_install_plan import disabled_install_plan, ORIGINAL, DISABLED, DISABLED_POSTFLIGHT
        sql = disabled_install_plan(PROJECT_REF)
        self.assertTrue(sql.endswith('\ncommit;\n'))
        self.assertNotIn(ORIGINAL+';', sql)
        self.assertIn(DISABLED+';', sql)
        self.assertNotRegex(sql, r'(?im)^\s*alter role\s+\S+\s+login\b')
        self.assertNotRegex(sql, r'(?im)^\s*(?:create|alter) role[^;]*\bpassword\b')
        last = 0
        for statement in candidate_statements(managed_auth=True):
            expected = DISABLED if statement == ORIGINAL else statement
            last = sql.index(expected.strip().rstrip(';')+';', last+1)
        self.assertGreater(sql.index(DISABLED_POSTFLIGHT.strip(), last), last)
        for ref in ('', 'other-project', None):
            with self.assertRaises(ValueError):
                disabled_install_plan(ref)

    def test_cli_requires_exact_project_and_explicit_review(self):
        script = ROOT / 'server/cloud_pilot_disabled_gateway_install_plan.py'
        for args in ([], ['--staging-project-ref', PROJECT_REF],
                     ['--staging-project-ref', 'other', '--confirm-disabled-plan-review']):
            result = subprocess.run([sys.executable, str(script), *args], capture_output=True)
            self.assertNotEqual(result.returncode, 0)
            self.assertEqual(result.stdout, b'')
        result = subprocess.run([sys.executable, str(script), '--staging-project-ref',
                                 PROJECT_REF, '--confirm-disabled-plan-review'], capture_output=True, check=True)
        from cloud_pilot_disabled_gateway_install_plan import disabled_install_plan
        self.assertEqual(result.stdout.decode('utf-8'), disabled_install_plan(PROJECT_REF))


class DisabledGatewayReview(unittest.TestCase):
    def test_read_only_and_explicit_target(self):
        from cloud_pilot_disabled_gateway_review import review_sql, review_statements
        sql = review_sql(PROJECT_REF)
        self.assertIn('repeatable read read only;', sql)
        self.assertTrue(sql.endswith('\nrollback;\n'))
        self.assertNotRegex(sql, r'(?im)^\s*(?:commit|grant|revoke|alter|drop|truncate|create|insert|update|delete)\b')
        last = 0
        for statement in review_statements():
            last = sql.index(statement.strip().rstrip(';')+';', last+1)
        self.assertGreater(sql.index('DISABLED_GATEWAY_REVIEW_PASS_ONLY', last), last)
        for ref in ('', 'other-project', None):
            with self.assertRaises(ValueError):
                review_sql(ref)

    def test_cli_requires_review_confirmation(self):
        script = ROOT / 'server/cloud_pilot_disabled_gateway_review.py'
        for args in ([], ['--staging-project-ref', PROJECT_REF],
                     ['--staging-project-ref', 'other', '--confirm-read-only-review']):
            result = subprocess.run([sys.executable, str(script), *args], capture_output=True)
            self.assertNotEqual(result.returncode, 0)
            self.assertEqual(result.stdout, b'')
        result = subprocess.run([sys.executable, str(script), '--staging-project-ref',
                                 PROJECT_REF, '--confirm-read-only-review'], capture_output=True, check=True)
        from cloud_pilot_disabled_gateway_review import review_sql
        self.assertEqual(result.stdout.decode('utf-8'), review_sql(PROJECT_REF))


class DisabledGatewayRecoveryPlan(unittest.TestCase):
    def test_restricted_reverse_only(self):
        from cloud_pilot_disabled_gateway_recovery_plan import recovery_plan, recovery_statements, RECOVERY_GUARD
        from cloud_pilot_bound_gateway_rehearsal import bound_guard
        from cloud_pilot_disabled_gateway_review import review_statements
        sql = recovery_plan(PROJECT_REF)
        self.assertTrue(sql.endswith('\ncommit;\n'))
        self.assertNotRegex(sql, r'(?im)^\s*(?:drop owned|reassign owned|drop table|truncate|delete|insert|update)\b')
        self.assertNotRegex(sql, r'(?im)^\s*drop [^;]*\bcascade\b')
        last = 0
        for statement in (*review_statements(), RECOVERY_GUARD, *recovery_statements(), bound_guard()):
            last = sql.index(statement.strip().rstrip(';')+';', last+1)
        self.assertGreater(sql.index('DISABLED_GATEWAY_RECOVERY_PLAN_POSTFLIGHT_PASS', last), last)
        for ref in ('', 'other-project', None):
            with self.assertRaises(ValueError):
                recovery_plan(ref)

    def test_cli_requires_exact_target_and_confirmation(self):
        script = ROOT / 'server/cloud_pilot_disabled_gateway_recovery_plan.py'
        for args in ([], ['--staging-project-ref', PROJECT_REF],
                     ['--staging-project-ref', 'other', '--confirm-recovery-plan-review']):
            result = subprocess.run([sys.executable, str(script), *args], capture_output=True)
            self.assertNotEqual(result.returncode, 0)
            self.assertEqual(result.stdout, b'')
        result = subprocess.run([sys.executable, str(script), '--staging-project-ref',
                                 PROJECT_REF, '--confirm-recovery-plan-review'], capture_output=True, check=True)
        from cloud_pilot_disabled_gateway_recovery_plan import recovery_plan
        self.assertEqual(result.stdout.decode('utf-8'), recovery_plan(PROJECT_REF))


if __name__ == '__main__':
    unittest.main()
