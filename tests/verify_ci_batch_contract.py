"""Check CI batching retains each standalone ViewModel suite and its sources."""
from pathlib import Path
import os
import subprocess
import tempfile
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

    def test_coroutines_resolver_ignores_timing_function_and_follows_symlink(self):
        runner = RUNNER.read_text()
        resolver = runner.split("KOTLIN_BIN=", 1)[1].split("viewmodel_sources=(", 1)[0]
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            compiler = root / "kotlin" / "bin" / "kotlinc"
            compiler.parent.mkdir(parents=True)
            compiler.write_text("#!/bin/sh\nexit 0\n")
            compiler.chmod(0o755)
            jar = root / "kotlin" / "lib" / "kotlinx-coroutines-core-jvm.jar"
            jar.parent.mkdir()
            jar.touch()  # Synthetic path fixture only, never used as a compiler dependency.
            bin_dir = root / "path"
            bin_dir.mkdir()
            (bin_dir / "kotlinc").symlink_to(compiler)
            env = dict(os.environ, PATH=f"{bin_dir}:{os.environ['PATH']}")
            env.pop("COROUTINES_JAR", None)
            command = ('set -euo pipefail\nkotlinc() { command kotlinc "$@"; }\n'
                       'KOTLIN_BIN=' + resolver + '\nprintf "%s\\n" "$COROUTINES_JAR"')
            result = subprocess.run(["bash", "-c", command], env=env, cwd=root,
                                    text=True, capture_output=True, timeout=10)
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertEqual(Path(result.stdout.strip()).resolve(), jar.resolve())
            # A caller-supplied explicit jar remains supported.
            override = root / "override.jar"
            override.touch()
            result = subprocess.run(["bash", "-c", command],
                                    env=dict(env, COROUTINES_JAR=str(override)), cwd=root,
                                    text=True, capture_output=True, timeout=10)
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertEqual(Path(result.stdout.strip()), override)
            jar.unlink()
            result = subprocess.run(["bash", "-c", command], env=env, cwd=root,
                                    text=True, capture_output=True, timeout=10)
            self.assertNotEqual(result.returncode, 0)
            self.assertIn("Set COROUTINES_JAR", result.stderr)
