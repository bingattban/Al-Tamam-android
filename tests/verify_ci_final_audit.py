"""Final CI audit: protected original tests, fail-closed evidence and measurement."""
from datetime import datetime
import hashlib
import json
from pathlib import Path
import subprocess
import unittest
from ci_compare_observations import summarize
from ci_observe import ROLES
from ci_device_partitions import partition
from ci_parallel_evidence import GROUPS

ROOT=Path(__file__).resolve().parents[1]

def git_blob(data):
    return hashlib.sha1(b"blob "+str(len(data)).encode()+b"\0"+data).hexdigest()

class FinalAudit(unittest.TestCase):
    def test_original_suite_and_sql_bytes(self):
        protected=json.loads((ROOT/"tests/ci_final_protected_inventory.json").read_text())["git_blob_sha1"]
        self.assertEqual(sum(p.endswith(".py") for p in protected),149)
        self.assertEqual(sum(p.endswith(".kt") for p in protected),78)
        self.assertEqual(sum(p.endswith(".sql") for p in protected),32)
        changed=[p for p,sha in protected.items() if not (ROOT/p).is_file()
                 or git_blob((ROOT/p).read_bytes())!=sha]
        self.assertEqual(changed,[])
        self.assertNotEqual(git_blob(b"fixture"),git_blob(b"changed"))
        self.assertEqual(partition(GROUPS),16)

    def test_historical_evidence_is_not_controlled_benchmark(self):
        data=json.loads((ROOT/"tests/ci_final_observed_runs.json").read_text())
        self.assertEqual(len(data["runs"]),10)
        self.assertEqual(len({r["run"] for r in data["runs"]}),10)
        for r in data["runs"]:
            start=datetime.fromisoformat(r["run_started_at"])
            end=datetime.fromisoformat(r["last_job_completed_at"])
            self.assertEqual((end-start).total_seconds(),r["elapsed_seconds"])
            self.assertEqual(r["conclusion"],"success")
            self.assertEqual(r["jobs_success"],7)
        self.assertIn("not a controlled comparison",data["scope"])
        self.assertEqual(data["baseline_coverage"]["python_each"],907)
        self.assertEqual(data["latest_coverage"]["python_each"],927)

    def test_observation_rejects_invalid_resources_and_repeated_run(self):
        rows=[dict(source="a"*40,run=str(i),attempt="1",event="push",role=role,exit_code=0,
                   image="fixture",os="Linux",arch="X64",logical_cpus=4,
                   runner_memory_total_kib=16078392 if i==1 else 16367500,
                   sample_count=2,runner_cpu_busy_pct=50,elapsed_seconds=i)
              for i in (1,2,3) for role in ROLES]
        self.assertEqual(summarize(rows)["runs"],3)
        for key,val in (("runner_cpu_busy_pct",float("nan")),("runner_cpu_busy_pct",101),
                        ("runner_memory_total_kib",100),("logical_cpus",0),("exit_code",1),
                        ("elapsed_seconds",float("inf"))):
            with self.subTest(key=key),self.assertRaises(ValueError):
                summarize([dict(rows[0],**{key:val})]+rows[1:])
        repeated=[dict(r,run="1",attempt=r["run"]) for r in rows]
        with self.assertRaises(ValueError):
            summarize(repeated)

    def test_low_resources_do_not_select_tuned_profile(self):
        source=(ROOT/"tests/run_android_build_checks.sh").read_text()
        helper=source.split("ci_gradle_profile() {",1)[1].split("\n}",1)[0]
        for cpu,ram in (("1","16777216"),("4","1"),("unknown","16777216"),("4","unknown")):
            p=subprocess.run(["bash","-c","ci_gradle_profile() {"+helper+
                              '\n}\nci_gradle_profile "$1" "$2"',"fixture",cpu,ram],
                             capture_output=True,text=True,check=True,timeout=5)
            self.assertEqual(p.stdout.strip(),"baseline")
        self.assertIn("--no-build-cache",source)
        self.assertIn("--configuration-cache-problems=fail",source)
