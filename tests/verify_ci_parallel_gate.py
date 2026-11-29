"""Verify publish gate failure cases without a live GitHub token."""
import unittest
from wait_ci_gates import REQUIRED, evaluate


def job(name, status="completed", conclusion="success", run_id=42, run_attempt=2):
    return dict(name=name, status=status, conclusion=conclusion, run_id=run_id, run_attempt=run_attempt)


def payload(*jobs):
    return dict(total_count=len(jobs), jobs=list(jobs))


class ParallelGate(unittest.TestCase):
    def test_both_success(self):
        self.assertEqual(evaluate(payload(*(job(n) for n in REQUIRED)), 42, 2), [])

    def test_wait_for_missing_and_running(self):
        self.assertEqual(evaluate(payload(job(REQUIRED[0], "in_progress", None)), 42, 2), list(REQUIRED))

    def test_failure_cancellation_and_skip_block(self):
        for conclusion in ("failure", "cancelled", "skipped", "timed_out", "neutral", None):
            with self.subTest(conclusion=conclusion), self.assertRaises(ValueError):
                evaluate(payload(job(REQUIRED[0]), job(REQUIRED[1], conclusion=conclusion)), 42, 2)

    def test_wrong_run_attempt_and_duplicate_block(self):
        for jobs in ((job(REQUIRED[0], run_id=41),), (job(REQUIRED[0], run_attempt=1),),
                     (job(REQUIRED[0]), job(REQUIRED[0]))):
            with self.subTest(jobs=jobs), self.assertRaises(ValueError):
                evaluate(payload(*jobs), 42, 2)

    def test_incomplete_page_blocks(self):
        with self.assertRaises(ValueError):
            evaluate(dict(total_count=2, jobs=[job(REQUIRED[0])]), 42, 2)
