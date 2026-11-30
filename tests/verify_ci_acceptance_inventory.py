"""CI-10: guard the pre-optimization acceptance inventory.

This is an inventory check, not proof of behavioral equivalence. Existing
runtime suites, device acceptance and publication gates still must pass.
Intentional future replacement of a baseline test requires a reviewed update
to the manifest with equivalent or stronger coverage.
"""
import ast
import json
from pathlib import Path
import re
import unittest

ROOT = Path(__file__).resolve().parents[1]
BASELINE = ROOT / "tests/ci_acceptance_baseline.json"


class AcceptanceInventory(unittest.TestCase):
    def setUp(self):
        self.baseline = json.loads(BASELINE.read_text(encoding="utf-8"))

    def test_original_acceptance_files_remain(self):
        files = self.baseline["required_files"]
        self.assertEqual(len(files), len(set(files)))
        self.assertGreaterEqual(len(files), 275)
        missing = [name for name in files if not (ROOT / name).is_file()]
        self.assertEqual(missing, [], f"Missing baseline acceptance files: {missing}")

    def test_original_methods_in_modified_gate_suites_remain(self):
        for name, expected in self.baseline["original_methods_in_modified_python_suites"].items():
            with self.subTest(file=name):
                tree = ast.parse((ROOT / name).read_text(encoding="utf-8"))
                actual = {node.name for node in ast.walk(tree)
                          if isinstance(node, (ast.FunctionDef, ast.AsyncFunctionDef))}
                self.assertFalse(set(expected) - actual, set(expected) - actual)

    def test_kotlin_inventory_remains_and_runtime_coverage_is_enforced(self):
        baseline = {Path(p).stem for p in self.baseline["required_files"]
                    if re.fullmatch(r"tests/verify_.*\.kt", p)}
        actual = {p.stem for p in (ROOT / "tests").glob("verify_*.kt")}
        self.assertGreaterEqual(len(baseline), self.baseline["expected_minimum_kotlin_suites"])
        self.assertFalse(baseline - actual)
        runner = (ROOT / "tests/run_f_phase_checks.sh").read_text()
        self.assertIn('python3 tests/check_host_coverage.py "$completed"', runner)
        coverage = (ROOT / "tests/check_host_coverage.py").read_text()
        self.assertIn("missing", coverage)
        self.assertIn("repeated", coverage)

    def test_device_inventory_remains_and_real_cloud_gate_is_required(self):
        device = (ROOT / "app/src/androidTest/java/com/altamam/app/FoundationInstrumentation.kt").read_text()
        groups = re.findall(r'^\s*runCheck\("([^"]+)",', device, re.M)
        self.assertGreaterEqual(len(groups), self.baseline["expected_minimum_device_groups"])
        self.assertEqual(len(groups), len(set(groups)))
        cloud = (ROOT / "tests/run_cloud_acceptance.sh").read_text()
        self.assertIn("tests/run_cloud_sql_checks.py --with-gateway", cloud)
        from review_local_acceptance_evidence import DB_MARKERS
        self.assertIn("cloud_logs_pass", cloud)
        self.assertIn("PASS: 11 schema files and 11 SQL fixture suites", DB_MARKERS)
        self.assertIn("PASS: real gateway normal/override, commit failure, rollback, contention and replay", DB_MARKERS)
