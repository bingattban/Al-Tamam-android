"""Build configuration guard and isolated command-runner contract tests (not APK tests)."""
import hashlib
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[1]
WRAPPER = ROOT / 'gradle/wrapper'
APP = (ROOT / 'app/build.gradle.kts').read_text()
TOP = (ROOT / 'build.gradle.kts').read_text()
CATALOG = (ROOT / 'gradle/libs.versions.toml').read_text()
SCRIPT = ROOT / 'tests/run_android_build_checks.sh'


class BuildCompatibility(unittest.TestCase):
    def test_distribution_is_pinned_to_verified_official_binary(self):
        props = dict(line.split('=', 1) for line in (WRAPPER / 'gradle-wrapper.properties').read_text().splitlines()
                     if line and not line.startswith('#'))
        self.assertEqual(props['distributionUrl'], r'https\://services.gradle.org/distributions/gradle-9.6.1-bin.zip')
        self.assertEqual(props['distributionSha256Sum'], '9c0f7faeeb306cb14e4279a3e084ca6b596894089a0638e68a07c945a32c9e14')

    def test_existing_wrapper_jar_is_known_official_older_wrapper(self):
        # Official published checksum shared by Gradle 8.10 through 8.12.1.
        self.assertEqual(hashlib.sha256((WRAPPER / 'gradle-wrapper.jar').read_bytes()).hexdigest(),
                         '2db75c40782f5e8ba1fc278a5574bab070adccb2d21ca5a6e5ed840888448046')

    def test_approved_toolchain_pins_unchanged(self):
        self.assertIn('agp = "9.3.1"', CATALOG)
        self.assertIn('kotlin = "2.3.21"', CATALOG)
        self.assertIn('kotlin-gradle-plugin:2.3.21', TOP)
        for artifact in ('kotlin-stdlib', 'kotlin-stdlib-jdk7', 'kotlin-stdlib-jdk8'):
            self.assertIn(f'{artifact}:2.3.21', APP)
        self.assertIn('version.ref = "kotlin"', CATALOG)

    def test_sdk_and_jvm_target_contract(self):
        for text in ('compileSdk = 36', 'minSdk = 29', 'targetSdk = 36',
                     'sourceCompatibility = JavaVersion.VERSION_17', 'targetCompatibility = JavaVersion.VERSION_17',
                     'JvmTarget.fromTarget("17")'):
            self.assertIn(text, APP)

    def test_probe_and_phone_compatibility_remain_explicit(self):
        self.assertIn('if (sqlcipherProbe)', APP)
        self.assertIn('androidTestImplementation("net.zetetic:sqlcipher-android:4.17.0@aar")', APP)
        self.assertNotIn('\n    implementation("net.zetetic:', APP)
        self.assertIn('keepDebugSymbols.add("**/libandroidx.graphics.path.so")', APP)

    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.workspace = Path(self.tmp.name) / 'project'
        (self.workspace / 'tests').mkdir(parents=True)
        shutil.copyfile(SCRIPT, self.workspace / 'tests' / SCRIPT.name)
        shutil.copyfile(SCRIPT.with_name("check_build_integrity.py"), self.workspace / "tests/check_build_integrity.py")
        shutil.copytree(SCRIPT.resolve().parents[1] / "gradle/wrapper", self.workspace / "gradle/wrapper")
        # Stub runner proves ordering and stop-on-failure only. Never treated as a Gradle build.
        (self.workspace / 'gradlew').write_text('#!/bin/bash\nprintf "%s\\n" "$*" >> calls.log\n'
            'if [[ -n "${FAIL_TASK:-}" && "$*" == *"$FAIL_TASK"* ]]; then exit 9; fi\n'
            'if [[ -n "${UNRESOLVED_TASK:-}" && "$*" == *"$UNRESOLVED_TASK"* ]]; then echo "+--- demo:dependency:1 FAILED"; fi\n')
        self.env = {k: v for k, v in os.environ.items() if k not in ('ANDROID_HOME', 'ANDROID_SDK_ROOT', 'FAIL_TASK', 'UNRESOLVED_TASK')}
        self.env['TMPDIR'] = self.tmp.name

    def invoke(self, *args, sdk=True, fail=None, unresolved=None):
        env = self.env.copy()
        if sdk:
            env['ANDROID_HOME'] = str(Path(self.tmp.name) / 'synthetic-sdk')
        if fail:
            env['FAIL_TASK'] = fail
        if unresolved:
            env['UNRESOLVED_TASK'] = unresolved
        return subprocess.run(['bash', str(self.workspace / 'tests' / SCRIPT.name), *args],
                              env=env, cwd=self.workspace, capture_output=True, text=True, timeout=10)

    def calls(self):
        p = self.workspace / 'calls.log'
        return p.read_text().splitlines() if p.exists() else []

    def test_build_only_isolated_order(self):
        result = self.invoke('debug')
        self.assertEqual(result.returncode, 0, result.stderr)
        calls = self.calls()
        self.assertEqual(len(calls), 7)
        self.assertIn('--version', calls[0])
        self.assertIn('debugCompileClasspath', calls[1])
        self.assertIn('debugRuntimeClasspath', calls[2])
        self.assertIn('debugAndroidTestCompileClasspath', calls[3])
        self.assertIn('debugAndroidTestRuntimeClasspath', calls[4])
        self.assertIn(':app:compileDebugKotlin', calls[5])
        self.assertIn(':app:lintDebug', calls[5])
        self.assertIn(':app:assembleDebugAndroidTest', calls[6])
        self.assertTrue(all('-PsqlcipherProbe=false' in c for c in calls[1:]))
        self.assertTrue(all('-PacceptanceSandbox=true' in c for c in calls[1:]))
        self.assertFalse(any('connected' in c or 'install' in c or 'Release' in c for c in calls))

    def test_probe_offline_is_explicit(self):
        self.assertEqual(self.invoke('probe', '--offline').returncode, 0)
        calls = self.calls()
        self.assertTrue(all('--offline' in c for c in calls))
        self.assertTrue(all('-PsqlcipherProbe=true' in c for c in calls[1:]))
        self.assertTrue(all('-PacceptanceSandbox=true' in c for c in calls[1:]))

    def test_failure_stops_before_assembly(self):
        result = self.invoke('debug', fail=':app:lintDebug')
        self.assertNotEqual(result.returncode, 0)
        self.assertEqual(len(self.calls()), 6)
        self.assertFalse(any(':app:assemble' in c for c in self.calls()))
        self.assertIn('FAIL: lint', result.stderr)

    def test_assembly_failure_does_not_report_success(self):
        result = self.invoke('probe', fail=':app:assembleDebug')
        self.assertNotEqual(result.returncode, 0)
        self.assertEqual(len(self.calls()), 8)
        self.assertNotIn('Build commands passed', result.stdout)

    def test_unresolved_dependency_report_fails_even_with_zero_exit(self):
        result = self.invoke('debug', unresolved='debugRuntimeClasspath')
        self.assertNotEqual(result.returncode, 0)
        self.assertEqual(len(self.calls()), 3)
        self.assertFalse(any(':app:assemble' in c or ':app:lint' in c for c in self.calls()))
        self.assertIn('contains unresolved dependencies', result.stderr)

    def test_kotlin_failure_stops_before_lint_and_assembly(self):
        result = self.invoke('normal', fail=':app:compileDebugKotlin')
        self.assertNotEqual(result.returncode, 0)
        self.assertEqual(len(self.calls()), 4)
        self.assertFalse(any(':app:assemble' in c or ':app:lint' in c for c in self.calls()))
        self.assertIn('FAIL: kotlin-compile', result.stderr)

    def test_unresolved_test_compile_dependency_blocks_build(self):
        result = self.invoke('probe', unresolved='debugAndroidTestCompileClasspath')
        self.assertNotEqual(result.returncode, 0)
        self.assertEqual(len(self.calls()), 4)
        self.assertIn('contains unresolved dependencies', result.stderr)

    def test_release_lint_is_not_disabled(self):
        self.assertIn('checkReleaseBuilds = true', APP)
        self.assertIn('abortOnError = true', APP)
        self.assertNotIn('checkReleaseBuilds = false', APP)

    def test_missing_sdk_and_invalid_mode_are_blocked(self):
        self.assertEqual(self.invoke('debug', sdk=False).returncode, 2)
        self.assertEqual(self.invoke('unknown').returncode, 2)
        self.assertEqual(self.invoke('debug', '--stacktrace').returncode, 2)
        self.assertEqual(self.calls(), [])

    def test_tampered_bootstrap_blocks_all_gradle_calls(self):
        (self.workspace / "gradle/wrapper/gradle-wrapper.jar").write_bytes(b"tampered")
        result = self.invoke("debug")
        self.assertNotEqual(result.returncode, 0)
        self.assertEqual(self.calls(), [])
        self.assertIn("FAIL: build integrity wrapper", result.stdout)

    def test_signing_workspace_is_blocked(self):
        (self.workspace / 'release.properties').touch()
        self.assertEqual(self.invoke('debug').returncode, 2)
        self.assertEqual(self.calls(), [])


if __name__ == '__main__':
    unittest.main()
