"""Regression checks for the isolated rolling APK version and current-run guard."""
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest

from check_field_apk_version import verify

ROOT = Path(__file__).resolve().parents[1]


class FieldVersionChecks(unittest.TestCase):
    def test_exact_manifest_identity(self):
        valid = ("package: name='com.altamam.app.acceptance' versionCode='421' "
                 "versionName='1.0-field.421' platformBuildVersionName='16'\n")
        self.assertEqual(verify(valid, 421), 421)
        for bad in (valid.replace("versionCode='421'", "versionCode='420'"),
                    valid.replace("versionName='1.0-field.421'", "versionName='1.0'"),
                    valid.replace("com.altamam.app.acceptance", "com.altamam.app"),
                    valid + valid, valid.replace("versionCode='421'", ""),
                    valid.rstrip() + " versionCode='421'\n", ""):
            with self.subTest(bad=bad), self.assertRaises(ValueError):
                verify(bad, 421)
        for expected in (0, 1, 2100000001, True, "421"):
            with self.subTest(expected=expected), self.assertRaises(ValueError):
                verify(valid, expected)

    def test_ci_version_context_and_baseline(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            (root / "tests").mkdir()
            for name in ("run_android_build_checks.sh", "check_build_integrity.py"):
                shutil.copyfile(ROOT / "tests" / name, root / "tests" / name)
            shutil.copytree(ROOT / "gradle/wrapper", root / "gradle/wrapper")
            (root / "gradlew").write_text('#!/bin/bash\nprintf "%s\\n" "$*" >> "$CALLS"\n')
            calls = root / "calls"
            env = dict(os.environ, ANDROID_HOME=str(root / "sdk"), TMPDIR=tmp,
                       CALLS=str(calls), CI="true", GITHUB_ACTIONS="true",
                       GITHUB_RUN_NUMBER="421", CI_FIELD_VERSION="421",
                       CI_BATCH_DEPENDENCIES="false", CI_BATCH_RELEASE_CHECKS="false",
                       CI_GRADLE_PROFILE="baseline")
            def run(mode="debug", extra=(), **overrides):
                calls.unlink(missing_ok=True)
                result = subprocess.run(["bash", str(root / "tests/run_android_build_checks.sh"), mode, *extra],
                                        env=dict(env, **overrides), capture_output=True,
                                        text=True, timeout=20)
                return result, calls.read_text().splitlines() if calls.exists() else []
            result, records = run()
            self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
            self.assertEqual(len(records), 7)
            self.assertTrue(all("-PfieldPreviewVersion=421" in row for row in records))
            for mode, extra, overrides in (
                    ("debug", (), {"CI_FIELD_VERSION":"420"}),
                    ("debug", (), {"CI_FIELD_VERSION":"0421", "GITHUB_RUN_NUMBER":"0421"}),
                    ("debug", (), {"CI_FIELD_VERSION":"2100000001", "GITHUB_RUN_NUMBER":"2100000001"}),
                    ("debug", (), {"CI_FIELD_VERSION":"1", "GITHUB_RUN_NUMBER":"1"}),
                    ("debug", (), {"CI":"false"}),
                    ("debug", (), {"GITHUB_ACTIONS":"false"}),
                    ("debug", ("--offline",), {}),
                    ("release", (), {}),
                    ("probe", (), {}),
                    ("normal", (), {})):
                with self.subTest(mode=mode, extra=extra, overrides=overrides):
                    result, records = run(mode, extra, **overrides)
                    self.assertNotEqual(result.returncode, 0)
                    self.assertEqual(records, [])
            result, records = run(CI_FIELD_VERSION="")
            self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
            self.assertEqual(len(records), 7)
            self.assertFalse(any("fieldPreviewVersion" in row for row in records))

    def test_version_override_is_debug_only_and_verified_before_transfer(self):
        gradle = (ROOT / "app/build.gradle.kts").read_text()
        self.assertIn('versionCode = 1', gradle)
        self.assertIn('versionName = "1.0"', gradle)
        self.assertIn('require(acceptanceSandbox && !sqlcipherProbe && !cloudPilot && !officialSigning', gradle)
        self.assertIn('onVariants(selector().withBuildType("debug"))', gradle)
        self.assertIn('output.versionCode.set(number)', gradle)
        self.assertIn('output.versionName.set("1.0-field.$number")', gradle)
        workflow = (ROOT / ".github/workflows/android-acceptance.yml").read_text()
        self.assertIn("CI_FIELD_VERSION: ${{ inputs.full_benchmark != true && github.run_number || '' }}", workflow)
        build = (ROOT / "tests/build_ci_apk_pair.sh").read_text()
        self.assertLess(build.index("check_field_apk_version.py"), build.index('cp "$app" "$out/app.apk"'))
        self.assertLess(build.index('cp "$app" "$out/app.apk"'), build.index("ci_parallel_evidence.py create-pair"))


if __name__ == "__main__":
    unittest.main()
