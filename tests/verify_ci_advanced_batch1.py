"""Regression tests for phases 100–102: measurements, cache scope, full coverage."""
from copy import deepcopy
import json
from pathlib import Path
import unittest
from ci_timing_report import REQUIRED, collect, compare
from ci_device_partitions import MANIFEST, partition, verify
from verify_device_completion import EXPECTED

ROOT = Path(__file__).resolve().parents[1]

class AdvancedCi(unittest.TestCase):
    def test_timing_collect_and_compare(self):
        log = "\n".join(f"CI_TIMING {name} 10.000 seconds" for name in REQUIRED)
        env = {"GITHUB_SHA": "a"*40, "GITHUB_RUN_ID": "1", "GITHUB_RUN_ATTEMPT": "1",
               "ImageVersion": "fixture", "RUNNER_OS": "Linux", "RUNNER_ARCH": "X64"}
        records = [collect(log, dict(env, GITHUB_RUN_ID=str(i))) for i in range(1,4)]
        self.assertEqual(compare(records)["median_seconds"], 10.0)
        with self.assertRaises(ValueError):
            collect(log + "\nCI_TIMING android-total 1 seconds", env)
        with self.assertRaises(ValueError):
            collect(log.replace("CI_TIMING android-total", "missing"), env)
        for key, val in (("source", "b"*40), ("image", "other"), ("actual_profile", "tuned"),
                         ("sdk_cache_hit", "true"), ("cold_sdk", "true")):
            altered = deepcopy(records)
            altered[-1][key] = val
            with self.subTest(key=key), self.assertRaises(ValueError):
                compare(altered)
        with self.assertRaises(ValueError):
            compare([records[0]]*3)

    def test_cache_scope_and_trusted_save(self):
        workflow = (ROOT / ".github/workflows/android-acceptance.yml").read_text()
        restore = workflow.split("name: Restore immutable emulator packages",1)[1].split("name: Android build",1)[0]
        save = workflow.split("name: Save verified emulator packages from main only",1)[1]
        for block in (restore, save):
            self.assertIn("/emulator", block)
            self.assertIn("/system-images/android-35/google_apis/x86_64", block)
            self.assertIn("hashFiles('tests/prepare_android_sdk.sh')", block)
            self.assertNotIn("restore-keys", block)
            self.assertNotIn(".android", block)
            self.assertNotIn("app/build", block)
        self.assertIn("github.event_name == 'push'", save)
        self.assertIn("github.ref == 'refs/heads/main'", save)
        self.assertIn("success()", save)
        self.assertLess(workflow.index("Publish test APK only after all gates succeed"),
                        workflow.index("Save verified emulator packages from main only"))
        self.assertIn("set -o pipefail", workflow)

    def test_partition_exact_cover_and_original_full_run(self):
        groups = json.loads(MANIFEST.read_text())["groups"]
        log = "\n".join(line for name in EXPECTED for line in
                        (f"CI_CHECK_START: {name}", f"CI_CHECK_PASS: {name} (1ms)"))
        self.assertEqual(verify(log, groups), 16)
        with self.assertRaises(ValueError):
            verify(log.splitlines()[0], groups)
        for mode in ("missing", "duplicate", "reordered"):
            changed = deepcopy(groups)
            if mode == "missing":
                changed["foundation"].pop()
            elif mode == "duplicate":
                changed["repository"].append(changed["attendance"][0])
            else:
                changed["repository"].reverse()
            with self.subTest(mode=mode), self.assertRaises(ValueError):
                partition(changed)
        source = (ROOT / "tests/run_android_ci.sh").read_text()
        self.assertIn("python3 tests/verify_device_completion.py", source)
        self.assertLess(source.index("python3 tests/ci_device_partitions.py"),
                        source.index('cp "$app" "$out/'))
