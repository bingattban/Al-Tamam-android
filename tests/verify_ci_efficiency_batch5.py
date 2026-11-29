"""Regressions for host balancing, evidence snapshots and adaptive date polling."""
from datetime import datetime
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch
from ci_device_date_guard import ZONE, WAIT_LIMIT, wait_for_window
import ci_parallel_evidence as evidence
from verify_ci_advanced_batch2 import ENV, log_for

ROOT=Path(__file__).resolve().parents[1]

class EfficiencyBatch5(unittest.TestCase):
    def test_host_two_workers_and_original_inventory(self):
        src=(ROOT/"tests/run_f_phase_checks.sh").read_text()
        for name in ("verify_lifecycle_task_queue","verify_read_task_executor","verify_dialog_states",
                     "verify_login_coordinator","verify_guarded_file_transfer",
                     "verify_local_read_queries","verify_section_c_closure"):
            self.assertEqual(src.count("mark_suite "+name+"\n"),1)
        self.assertLess(src.index("mark_suite verify_dialog_states"),src.index('standalone-suites-left.log'))
        self.assertLess(src.index('finish_pair "$left_pid" "$right_pid" read-alarm'),
                        src.index("kotlinc tests/daily_job_stubs/"))
        self.assertIn('java -Xmx32m',src)
        self.assertIn('python3 tests/check_host_coverage.py "$completed"',src)

    def test_verified_evidence_one_read_per_command(self):
        with tempfile.TemporaryDirectory() as tmp:
            base=Path(tmp);root=base/"pair";root.mkdir()
            env=dict(ENV,GITHUB_EVENT_NAME="pull_request",GITHUB_STEP_SUMMARY="")
            for name in evidence.FILES:
                (root/name).write_text(name)
            (root/"identity.json").write_text(json.dumps(evidence.pair_record(root,env)))
            results=base/"results";results.mkdir()
            for name in evidence.GROUPS:
                log=base/f"{name}.log";log.write_text(log_for(name))
                evidence.record(root,name,log,results/f"altamam-shard-1-{name}",env)
            with patch.object(evidence,"verify_pair",wraps=evidence.verify_pair) as pair, patch.object(evidence,"read_log",wraps=evidence.read_log) as read:
                self.assertEqual(evidence.summarize(root,results,env)["coverage"],15)
                self.assertEqual(pair.call_count,1)
                self.assertEqual(read.call_count,3)
            with patch.object(evidence,"verify_pair",wraps=evidence.verify_pair) as pair:
                evidence.prepare_pr(root,results,base/"out",env)
                self.assertEqual(pair.call_count,1)
            bad=results/"altamam-shard-1-attendance"/"instrumentation.log"
            bad.write_text(bad.read_text()+"\nFAIL: changed")
            with self.assertRaises(ValueError):
                evidence.summarize(root,results,env)
            with self.assertRaises(ValueError):
                evidence.prepare_pr(root,results,base/"bad-out",env)
            self.assertFalse((base/"bad-out").exists())

    def test_adaptive_midnight_retains_window_and_limit(self):
        start=datetime(2026,11,29,23,49,31,tzinfo=ZONE).timestamp()
        elapsed=[0.0];polls=[]
        def sleep(seconds):
            polls.append(seconds);elapsed[0]+=seconds
        day=wait_for_window(lambda:start+elapsed[0],lambda:elapsed[0],sleep,max_poll=60)
        self.assertEqual(day,"2026-11-30")
        self.assertGreaterEqual(elapsed[0],629)
        self.assertLessEqual(elapsed[0],WAIT_LIMIT)
        self.assertLess(len(polls),20)
        self.assertTrue(all(0<s<=60 for s in polls))
        elapsed[0]=0
        with self.assertRaises(TimeoutError):
            wait_for_window(lambda:start,lambda:elapsed[0],sleep,max_poll=60)
        self.assertEqual(elapsed[0],WAIT_LIMIT)
        for value in (0,61,-1):
            with self.assertRaises(ValueError):
                wait_for_window(max_poll=value)
