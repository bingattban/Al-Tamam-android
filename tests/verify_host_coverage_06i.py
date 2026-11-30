from pathlib import Path
import unittest
from check_host_coverage import verify


class HostCoverage(unittest.TestCase):
    def test_exact_coverage(self):
        self.assertEqual(verify(['a', 'b'], ['b', 'a']), 2)

    def test_missing_suite(self):
        with self.assertRaisesRegex(ValueError, 'missing=.*b'):
            verify(['a', 'b'], ['a'])

    def test_duplicate_suite(self):
        with self.assertRaisesRegex(ValueError, 'repeated=.*a'):
            verify(['a'], ['a', 'a'])

    def test_unexpected_suite(self):
        with self.assertRaisesRegex(ValueError, 'extra=.*b'):
            verify(['a'], ['a', 'b'])

    def test_runner_checks_coverage_before_success(self):
        runner = (Path(__file__).parent / 'run_f_phase_checks.sh').read_text()
        self.assertLess(runner.index('python3 tests/check_host_coverage.py'), runner.index('All host suites completed.'))
        self.assertIn('mark_suite "$name"', runner)
