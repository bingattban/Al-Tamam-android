"""Regressions for recorded full acceptance metrics."""
from copy import deepcopy
import json
from pathlib import Path
import unittest
from ci_full_benchmark_report import report

ROOT=Path(__file__).resolve().parents[1]

class FullBenchmarkReport(unittest.TestCase):
    def setUp(self):
        self.data=json.loads((ROOT/"tests/ci_full_benchmark_observed.json").read_text())

    def test_recorded_metrics(self):
        result=report(self.data)
        self.assertEqual(result["runs"],3)
        self.assertEqual(result["wall_seconds"],642)
        self.assertEqual(result["full_start_after_build_seconds"],198)
        self.assertEqual(result["max_device_start_after_build_seconds"],198)
        self.assertAlmostEqual(result["build_seconds"],140.513)
        self.assertAlmostEqual(result["full_device_seconds"],291.133)
        self.assertIn("Not a controlled before/after speedup",result["scope"])

    def test_invalid_evidence(self):
        for case in ("duplicate_run","missing_job","failed_job","changed_source","bad_elapsed","bad_cache",
                     "bad_coverage","bad_profile","missing_artifact","duplicate_job","bad_memory","bad_duration"):
            with self.subTest(case=case):
                data=deepcopy(self.data)
                r=data["runs"][0]
                if case=="duplicate_run": data["runs"][1]["run"]=r["run"]
                if case=="missing_job": r["jobs"].pop()
                if case=="failed_job": r["jobs"][0]["conclusion"]="failure"
                if case=="changed_source": r["source"]="b"*40
                if case=="bad_elapsed": r["elapsed_seconds"]+=1
                if case=="bad_cache": r["sdk_cache_hit"]=False
                if case=="bad_coverage": r["coverage"]["device"]=14
                if case=="bad_profile": r["profile"]="baseline"
                if case=="missing_artifact": r["tested_apk"]=False
                if case=="duplicate_job": r["jobs"][1]["job"]=r["jobs"][0]["job"]
                if case=="bad_memory": r["jobs"][0]["runner_memory_kib"]=100
                if case=="bad_duration": r["jobs"][0]["command_seconds"]=float("nan")
                with self.assertRaises(ValueError):
                    report(data)
