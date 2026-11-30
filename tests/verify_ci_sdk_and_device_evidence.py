"""Phase 98: exercise SDK reuse and strict per-group completion with synthetic inputs."""
import os
from pathlib import Path
import re
import subprocess
import tempfile
import unittest
from verify_device_completion import EXPECTED, validate

ROOT = Path(__file__).resolve().parents[1]

class DeviceCompletion(unittest.TestCase):
    def test_expected_groups_equal_instrumentation_registry(self):
        source = (ROOT / "app/src/androidTest/java/com/altamam/app/FoundationInstrumentation.kt").read_text()
        self.assertEqual(re.findall(r'^\s*runCheck\("([^"]+)"\)', source, re.M), EXPECTED)

    def test_full_sequence_required(self):
        lines = [line for name in EXPECTED for line in
                 (f"CI_CHECK_START: {name}", f"CI_CHECK_PASS: {name} (1ms)")]
        self.assertEqual(validate("\n".join(lines)), 15)
        cases = [lines[:-1], lines[2:], lines + lines[:2], lines[2:4] + lines[:2] + lines[4:],
                 lines[:-1] + ["CI_CHECK_PASS: invalid (1ms)"],
                 lines[:-1] + [f"CI_CHECK_PASS: {EXPECTED[-1]}"],
                 lines[:-1] + [f"CI_CHECK_PASS: {EXPECTED[-1]} (-1ms)"]]
        for case in cases:
            with self.subTest(case=case[-1]):
                with self.assertRaises(ValueError):
                    validate("\n".join(case))

    def test_runtime_gate_precedes_artifact(self):
        source = (ROOT / "tests/run_android_ci.sh").read_text()
        self.assertLess(source.index('INSTRUMENTATION_CODE: -1'),
                        source.index('python3 tests/verify_device_completion.py "$log"'))
        self.assertLess(source.index('python3 tests/verify_device_completion.py "$log"'),
                        source.index('cp "$app" "$out/'))

class SdkPreparation(unittest.TestCase):
    def test_reuse_missing_and_forced_refresh(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            sdk = root / "sdk"
            packages = {
                "platforms/android-36": ("AndroidVersion.ApiLevel=36", ["android.jar"]),
                "build-tools/36.0.0": ("Pkg.Revision=36.0.0", ["aapt", "aapt2", "apksigner", "zipalign", "d8"]),
                "platform-tools": ("Pkg.Revision=36.0.0", ["adb"]),
                "emulator": ("Pkg.Revision=36.1.0", ["emulator", "qemu/linux-x86_64/qemu-system-x86_64"]),
                "system-images/android-35/google_apis/x86_64": (
                    "AndroidVersion.ApiLevel=35\nSystemImage.Abi=x86_64\nSystemImage.TagId=google_apis",
                    ["system.img", "vendor.img", "ramdisk.img", "kernel-ranchu"]),
            }
            for folder, (properties, files) in packages.items():
                p = sdk / folder
                p.mkdir(parents=True)
                (p / "source.properties").write_text(properties + "\n")
                for name in files:
                    f = p / name
                    f.parent.mkdir(parents=True, exist_ok=True)
                    f.write_text("synthetic fixture")
                    f.chmod(0o755)
            manager = sdk / "cmdline-tools/latest/bin/sdkmanager"
            manager.parent.mkdir(parents=True)
            manager.write_text('#!/bin/bash\nprintf "%s\\n" "$*" >> "$SDK_CALLS"\n')
            manager.chmod(0o755)
            calls = root / "calls"
            env = dict(os.environ, CI="true", GITHUB_ACTIONS="true", ANDROID_HOME=str(sdk),
                       SDK_CALLS=str(calls), CI_REFRESH_ANDROID_SDK="false")
            def run():
                return subprocess.run(["bash", str(ROOT / "tests/prepare_android_sdk.sh")],
                                      env=env, text=True, capture_output=True, timeout=15)
            result = run()
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertFalse(calls.exists(), "all verified packages must avoid downloads")
            self.assertEqual(result.stdout.count("CI_SDK_REUSE:"), 5)
            (sdk / "platforms/android-36/android.jar").unlink()
            result = run()
            self.assertNotEqual(result.returncode, 0, "missing SDK must not pass fake install")
            self.assertEqual(calls.read_text().splitlines(), ["--licenses", "--install platforms;android-36"])
            (sdk / "platforms/android-36/android.jar").write_text("fixture")
            calls.unlink()
            env["CI_REFRESH_ANDROID_SDK"] = "true"
            result = run()
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertIn("--install platforms;android-36 build-tools;36.0.0 platform-tools emulator system-images;android-35;google_apis;x86_64",
                          calls.read_text())
