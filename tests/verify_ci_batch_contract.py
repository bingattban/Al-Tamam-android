"""Check CI batching retains each standalone ViewModel suite and its sources."""
from pathlib import Path
import re
import unittest

ROOT = Path(__file__).resolve().parents[1]
RUNNER = ROOT / "tests/run_f_phase_checks.sh"
EXPECTED = ["verify_home_viewmodel","verify_monthly_viewmodel","verify_daily_viewmodel","verify_correction_viewmodel","verify_personnel_viewmodel","verify_catalog_viewmodel","verify_reporting_viewmodels","verify_excel_import_viewmodel","verify_users_viewmodel","verify_notifications_viewmodel","verify_audit_viewmodel","verify_backup_viewmodel","verify_settings_viewmodel"]

class BatchContract(unittest.TestCase):
    def test_batch_inventory_and_individual_execution(self):
        runner = RUNNER.read_text()
        batch = runner.split("viewmodel_sources=(\n", 1)[1].split("\n)", 1)[0]
        paths = batch.split()
        self.assertEqual(paths, [f"tests/{n}.kt" for n in EXPECTED])
        tail = runner.split("viewmodel_sources=(\n", 1)[1]
        self.assertIn('"${viewmodel_sources[@]}" -include-runtime', tail)
        self.assertIn('for test in "${viewmodel_sources[@]}"; do', tail)
        self.assertLess(tail.index('java -cp "$TMP_DIR/viewmodels.jar:$COROUTINES_JAR"'), tail.index('mark_suite "$name"'))
        self.assertIn('set -euo pipefail', runner)
        for name in EXPECTED:
            self.assertTrue((ROOT / "tests" / (name + ".sh")).is_file())

    def test_batch_has_exact_union_of_standalone_production_sources(self):
        runner = RUNNER.read_text()
        command = runner.split('kotlinc -classpath "$COROUTINES_JAR"', 1)[1].split('-include-runtime', 1)[0]
        self.assertIn('tests/home_vm_stubs/ViewModel.kt "$D"/model/*.kt', command)
        def expand(text):
            result = set()
            for folder, names in re.findall(r'"\$D"/(ui/state|util)/\{([^}]+)\}\.kt', text):
                result.update(f"{folder}/{name}.kt" for name in names.split(","))
            return result
        standalone = set()
        for name in EXPECTED:
            script = (ROOT / "tests" / (name + ".sh")).read_text()
            self.assertIn('tests/home_vm_stubs/ViewModel.kt "$D"/model/*.kt', script)
            standalone.update(re.findall(r'"\$D/(ui/state/\w+\.kt|util/\w+\.kt)"', script))
            self.assertIn(f'tests/{name}.kt', script)
        self.assertEqual(expand(command), standalone)
