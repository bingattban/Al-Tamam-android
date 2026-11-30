"""Verify the diagnostic-only scope and actual recorded sample inventory."""
import json
import os
from pathlib import Path
import statistics
import subprocess
import unittest

ROOT=Path(__file__).resolve().parents[1]
BRANCH="refs/heads/ci-build-benchmark-balanced-129"
REPO="owner/repository"
WORKFLOW=REPO+"/.github/workflows/gradle-build-benchmark.yml@"+BRANCH

class BalancedBenchmark(unittest.TestCase):
    def test_scope_is_explicit_and_fails_closed(self):
        src=(ROOT/"tests/run_android_build_checks.sh").read_text()
        helper=src.split("ci_balanced_allowed() {",1)[1].split("\n}",1)[0]
        env=dict(os.environ,GITHUB_EVENT_NAME="push",CI_BUILD_BENCHMARK="true",
                 GITHUB_REF=BRANCH,GITHUB_REPOSITORY=REPO,GITHUB_WORKFLOW_REF=WORKFLOW)
        def allowed(**changes):
            return subprocess.run(["bash","-c","ci_balanced_allowed() {"+helper+"\n}\nci_balanced_allowed"],
                                  env=dict(env,**changes),capture_output=True,timeout=5).returncode==0
        self.assertTrue(allowed())
        self.assertTrue(allowed(GITHUB_EVENT_NAME="workflow_dispatch",CI_BUILD_BENCHMARK="false"))
        for changes in (dict(GITHUB_REF="refs/heads/main"),dict(GITHUB_EVENT_NAME="pull_request"),
                        dict(CI_BUILD_BENCHMARK="false"),dict(GITHUB_WORKFLOW_REF="other"),
                        dict(GITHUB_REPOSITORY="other/repo")):
            self.assertFalse(allowed(**changes))
        self.assertIn("if ci_balanced_allowed &&",src)
        self.assertIn("--max-workers=3",src)
        self.assertIn("cpus >= 4 && available_kib >= 10485760",src)
        self.assertIn("--no-build-cache",src)
        w=(ROOT/".github/workflows/gradle-build-benchmark.yml").read_text()
        for n in (1,2,3):
            self.assertIn(f"profile: balanced, sample: {n}",w)
        self.assertNotIn("CI_BUILD_BENCHMARK:",(ROOT/".github/workflows/android-acceptance.yml").read_text())

    def test_observed_results_and_decision(self):
        data=json.loads((ROOT/"tests/ci_build_benchmark_observed.json").read_text())
        samples=data["samples"]
        self.assertEqual(len({x["job"] for x in samples}),6)
        self.assertEqual({(x["profile"],x["sample"]) for x in samples},
                         {(p,n) for p in ("auto","baseline") for n in (1,2,3)})
        med={p:statistics.median(x["build_seconds"] for x in samples if x["profile"]==p)
             for p in ("auto","baseline")}
        self.assertAlmostEqual(med["auto"],139.324)
        self.assertAlmostEqual(med["baseline"],209.952)
        self.assertIn("not full acceptance",data["scope"])
