"""Regression coverage for bounded CI-only Gradle tuning.

The resource-policy cases and fake wrapper check arguments only. Actual
compilation, lint, instrumentation and performance remain real CI gates.
"""
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[1]
RUNNER = ROOT / "tests/run_android_build_checks.sh"

class GradleResourceProfile(unittest.TestCase):
    def test_resource_thresholds(self):
        text = RUNNER.read_text()
        function = text.split("ci_gradle_profile() {", 1)[1].split("\n}", 1)[0]
        for cpus, memory, expected in (
            ("4", "10485760", "tuned"), ("8", "16777216", "tuned"),
            ("2", "16777216", "baseline"), ("4", "10485759", "baseline"),
            ("4", "0", "baseline"), ("unknown", "16777216", "baseline"),
            ("4", "", "baseline"),
        ):
            with self.subTest(cpus=cpus, memory=memory):
                result = subprocess.run(["bash", "-c",
                    'set -euo pipefail\nci_gradle_profile() {' + function +
                    '\n}\nci_gradle_profile "$1" "$2"', "fixture", cpus, memory],
                    text=True, capture_output=True, timeout=5)
                self.assertEqual(result.returncode, 0, result.stderr)
                self.assertEqual(result.stdout.strip(), expected)

    def test_ci_only_profile_keeps_all_tasks_and_local_modes(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            (root / "tests").mkdir()
            shutil.copyfile(RUNNER, root / "tests" / RUNNER.name)
            shutil.copyfile(ROOT / "tests/check_build_integrity.py", root / "tests/check_build_integrity.py")
            shutil.copytree(ROOT / "gradle", root / "gradle")
            (root / "gradlew").write_text('#!/bin/bash\nprintf "%s\\n" "$*" >> "$CALLS"\n')
            env = dict(os.environ, CALLS=str(root / "calls"), ANDROID_HOME=str(root / "sdk"),
                       TMPDIR=tmp, CI="true", GITHUB_ACTIONS="true")
            def run(mode, profile, ci=True):
                calls = root / "calls"
                calls.unlink(missing_ok=True)
                result = subprocess.run(["bash", str(root / "tests" / RUNNER.name), mode],
                    env=dict(env, CI_GRADLE_PROFILE=profile, CI="true" if ci else "false"),
                    capture_output=True, text=True, timeout=20)
                return result, calls.read_text().splitlines() if calls.exists() else []
            base, b = run("debug", "baseline")
            self.assertEqual(base.returncode, 0, base.stderr)
            self.assertEqual(len(b), 7)
            self.assertTrue(all("--no-build-cache --no-configuration-cache" in c for c in b))
            auto, a = run("debug", "auto")
            self.assertEqual(auto.returncode, 0, auto.stderr)
            self.assertIn("CI_GRADLE_RESOURCES", auto.stdout)
            self.assertEqual(len(a), 7)
            for left, right in zip(a, b):
                self.assertEqual(left.replace("--max-workers=4 ", "").replace(
                    "-Dorg.gradle.jvmargs=-Xmx3072m -Dfile.encoding=UTF-8 ", ""), right)
            for mode in ("normal", "release", "probe"):
                result, calls = run(mode, "auto")
                self.assertEqual(result.returncode, 0, result.stderr)
                self.assertFalse(any("--max-workers=4" in c or "-Xmx3072m" in c for c in calls))
            result, calls = run("debug", "auto", ci=False)
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertFalse(any("--max-workers=4" in c or "-Xmx3072m" in c for c in calls))
            result, calls = run("debug", "invalid")
            self.assertEqual(result.returncode, 2)
            self.assertEqual(calls, [])

    def test_workflow_exposes_baseline_without_changing_gates(self):
        workflow = (ROOT / ".github/workflows/android-acceptance.yml").read_text()
        self.assertIn("options: [auto, baseline]", workflow)
        self.assertIn("CI_GRADLE_PROFILE:", workflow)
        self.assertIn("run: python3 tests/wait_ci_gates.py", workflow)
        self.assertIn("Publish test APK only after all gates succeed", workflow)
