"""Regression checks for the Phase 03A measurement harness, not device timing gates."""
import sqlite3
import tempfile
import unittest
from pathlib import Path
from benchmark_sqlite_baseline import DAYS, Q, Replay, fixture, measure


class PerformanceBaselineTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.db = sqlite3.connect(Path(self.temp.name) / 'fixture.sqlite')
        self.addCleanup(self.db.close)
        fixture(self.db, 3)

    def test_fixture_uses_v7_and_has_expected_records(self):
        self.assertEqual(self.db.execute('SELECT count(*) FROM daily_attendance').fetchone()[0], 3 * DAYS)
        self.assertEqual(self.db.execute('SELECT count(*) FROM employee_membership_periods').fetchone()[0], 3)
        self.assertEqual(self.db.execute('PRAGMA integrity_check').fetchone()[0], 'ok')
        self.assertEqual(self.db.execute('PRAGMA foreign_key_check').fetchall(), [])

    def test_replay_counts_and_result_sizes(self):
        for method, calls, rows in [('home', 13, 3), ('analytics', 3 * 3 * 31 + 2, 3 * 31), ('gaps', 1, 3 * DAYS)]:
            with self.subTest(method=method):
                r = Replay(self.db)
                self.assertEqual(getattr(r, method)(), rows)
                self.assertEqual(r.count, calls)
        result = measure(self.db, 'monthly', 2)
        self.assertEqual(result['result_rows_or_employees'], 3 * 31)
        self.assertEqual(result['sql_calls'], 2 + 3 * 3 + 3 * 31)
        self.assertEqual(len(result['samples_ms']), 2)
        self.assertIn('ORDER BY', Q['status'])


if __name__ == '__main__': unittest.main()
