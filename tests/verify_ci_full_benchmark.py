"""Guard reusable full acceptance names and the recorded worker decision."""
import json
from pathlib import Path
import statistics
import unittest
from wait_ci_gates import REQUIRED, evaluate, gate_names

ROOT=Path(__file__).resolve().parents[1]
ALL=REQUIRED+("android-build","android-device / attendance","android-device / repository","android-device / foundation")

class FullBenchmark(unittest.TestCase):
    def test_gate_scope_and_exact_job_inventory(self):
        self.assertEqual(gate_names(ALL,{}),ALL)
        for n in (1,2,3):
            ref=f"refs/heads/ci-full-benchmark-129-{n}"
            env=dict(CI_FULL_BENCHMARK="true",GITHUB_EVENT_NAME="push",GITHUB_REF=ref,
                     GITHUB_REPOSITORY="owner/repo",
                     GITHUB_WORKFLOW_REF=f"owner/repo/.github/workflows/full-acceptance-benchmark.yml@{ref}")
            expected=tuple("full / "+name for name in ALL)
            self.assertEqual(gate_names(ALL,env),expected)
            jobs=[dict(name=name,run_id=42,run_attempt=1,status="completed",conclusion="success")
                  for name in expected]
            payload=dict(jobs=jobs,total_count=len(jobs))
            self.assertEqual(evaluate(payload,42,1,expected),[])
            self.assertEqual(evaluate(payload,42,1,ALL),list(ALL))
            jobs[-1]["conclusion"]="failure"
            with self.assertRaises(ValueError):
                evaluate(payload,42,1,expected)
            for bad in (dict(GITHUB_REF="refs/heads/main"),dict(GITHUB_EVENT_NAME="pull_request"),
                        dict(GITHUB_WORKFLOW_REF="other"),dict(CI_FULL_BENCHMARK="unknown")):
                with self.assertRaises(ValueError):
                    gate_names(ALL,dict(env,**bad))

    def test_reuse_without_changing_original_acceptance(self):
        caller=(ROOT/".github/workflows/full-acceptance-benchmark.yml").read_text()
        self.assertIn("branches: [ci-full-benchmark-129-1, ci-full-benchmark-129-2, ci-full-benchmark-129-3]",caller)
        self.assertIn("uses: ./.github/workflows/android-acceptance.yml",caller)
        self.assertIn("full_benchmark: true",caller)
        self.assertIn("actions: read",caller)
        for forbidden in ("secrets:", "actions: write", "continue-on-error", "upload-artifact", "pull_request:"):
            self.assertNotIn(forbidden,caller)
        original=(ROOT/".github/workflows/android-acceptance.yml").read_text()
        self.assertIn("branches: [main]",original)
        self.assertIn("workflow_call:",original)
        self.assertIn("CI_FULL_BENCHMARK: ",original)
        self.assertIn("github.event_name != 'pull_request'",original)
        self.assertIn("wait_ci_gates.py --parallel",original)
        self.assertIn("sha256sum -c SHA256SUMS.txt",original)

    def test_recorded_nine_samples(self):
        data=json.loads((ROOT/"tests/ci_balanced_benchmark_observed.json").read_text())
        samples=data["samples"]
        self.assertEqual(len({x["job"] for x in samples}),9)
        self.assertEqual({(x["profile"],x["sample"]) for x in samples},
                         {(p,n) for p in ("auto","baseline","balanced") for n in (1,2,3)})
        med={p:statistics.median(x["build_seconds"] for x in samples if x["profile"]==p)
             for p in ("auto","baseline","balanced")}
        self.assertEqual(med,{"auto":128.266,"baseline":182.212,"balanced":145.407})
        self.assertIn("not full acceptance",data["scope"])
