"""Additive regression checks."""
import json
import os
from pathlib import Path
import subprocess
import sys
import unittest
from ci_observe import ROLES, utilization
from ci_compare_observations import summarize

ROOT=Path(__file__).resolve().parents[1]

class Observability(unittest.TestCase):
    def test_preserve_exit_and_run_once(self):
        for code in (0,7):
            p=subprocess.run([sys.executable,str(ROOT/"tests/ci_observe.py"),"core",
                              sys.executable,"-c",f"print('child-once'); raise SystemExit({code})"],
                             env=dict(os.environ,GITHUB_STEP_SUMMARY=""),capture_output=True,text=True,timeout=10)
            self.assertEqual(p.returncode,code)
            self.assertEqual(p.stdout.splitlines().count("child-once"),1)
            report=json.loads(next(x.split(" ",1)[1] for x in p.stdout.splitlines() if x.startswith("CI_OBSERVATION_JSON ")))
            self.assertEqual(report["exit_code"],code)

    def test_cpu(self):
        self.assertEqual(utilization((100,60,0,0),(200,100,0,0)),60)
        self.assertIsNone(utilization((100,60,0,0),(100,60,0,0)))

    def test_comparison(self):
        rows=[dict(source="a"*40,run=str(i),attempt="1",event="push",role=role,exit_code=0,
                   image="test",os="Linux",arch="X64",logical_cpus=4,runner_memory_total_kib=1000,
                   sample_count=2,runner_cpu_busy_pct=50,elapsed_seconds=i)
              for i in (1,2,3) for role in ROLES]
        self.assertEqual(summarize(rows)["median_role_seconds"]["core"],2)
        for bad in (rows[:-1],rows+[rows[0]],rows[:14],[dict(rows[0],exit_code=1)]+rows[1:],
                    [dict(rows[0],image="other")]+rows[1:]):
            with self.assertRaises(ValueError):
                summarize(bad)

    def test_gate_integration(self):
        w=(ROOT/".github/workflows/android-acceptance.yml").read_text()
        for role in ("core","build","device-full"):
            self.assertIn("ci_observe.py "+role+" bash",w)
        self.assertIn("wait_ci_gates.py --parallel",w)
        self.assertIn("ci_parallel_evidence.py aggregate",w)
        self.assertIn("sha256sum -c SHA256SUMS.txt",w)
        self.assertNotIn("continue-on-error",w)

    def test_source_package_preflight_before_gradle(self):
        workflow=(ROOT/".github/workflows/android-acceptance.yml").read_text()
        build=workflow.split("  android-build:\n",1)[1].split("  android-device:\n",1)[0]
        self.assertLess(build.index("verify_acceptance_06j.AcceptanceIsolation.test_source_package_has_one_cumulative_history_and_no_phase_documents"),
                        build.index("Restore Gradle dependencies and wrapper"))
        self.assertLess(build.index("Restore Gradle dependencies and wrapper"),
                        build.index("bash tests/build_ci_apk_pair.sh"))
        self.assertFalse((ROOT/"tests/CI_OBSERVABILITY.md").exists())
        self.assertIn("[PHASE 112–114 | CI observability]",(ROOT/"DEVELOPMENT_HISTORY.txt").read_text(encoding="utf-8"))
