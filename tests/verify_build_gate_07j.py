"""Exercise the real build gate with a fake Gradle process, without an Android SDK."""
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest

RUNNER = Path(__file__).with_name('run_android_build_checks.sh')


class BuildGate(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        (self.root / 'tests').mkdir()
        shutil.copyfile(RUNNER, self.root / 'tests' / RUNNER.name)
        shutil.copyfile(RUNNER.with_name("check_build_integrity.py"), self.root / "tests/check_build_integrity.py")
        shutil.copytree(RUNNER.resolve().parents[1] / "gradle/wrapper", self.root / "gradle/wrapper")
        (self.root / 'gradlew').write_text('''#!/usr/bin/env bash
printf '%s\\n' "$*" >> "$CALLS"
if [[ "$*" == *:app:dependencies* && "${FAIL_DEP:-}" == 1 ]]; then
    printf '%s\\n' 'dependency:1.0 FAILED'
fi
if [[ "$*" == *:app:lint* && "${FAIL_LINT:-}" == 1 ]]; then
    exit 1
fi
''')
        self.calls = self.root / 'calls.log'
        self.env = {**os.environ, 'CALLS': str(self.calls), 'ANDROID_HOME': str(self.root / 'fake-sdk'),
                    'TMPDIR': self.temp.name, 'FAIL_DEP': '0', 'FAIL_LINT': '0'}
        self.env.pop('ANDROID_SDK_ROOT', None)

    def run_gate(self, *args):
        proc = subprocess.run(['bash', str(self.root / 'tests' / RUNNER.name), *args],
                              env=self.env, capture_output=True, text=True, timeout=15)
        calls = self.calls.read_text().splitlines() if self.calls.exists() else []
        return proc, calls

    def test_normal_build_no_instrumentation(self):
        proc, calls = self.run_gate('normal', '--offline')
        self.assertEqual(proc.returncode, 0, proc.stderr)
        self.assertEqual(len(calls), 6)
        self.assertIn('debugCompileClasspath', calls[1])
        self.assertIn('debugRuntimeClasspath', calls[2])
        self.assertIn(':app:compileDebugKotlin', calls[3])
        self.assertIn(':app:lintDebug', calls[4])
        self.assertIn(':app:assembleDebug', calls[5])
        self.assertTrue(all('--offline' in call for call in calls))
        self.assertTrue(all('-PacceptanceSandbox=false' in call for call in calls[1:]))
        self.assertNotIn('AndroidTest', '\n'.join(calls))

    def test_release_has_explicit_lint_before_assemble(self):
        proc, calls = self.run_gate('release')
        self.assertEqual(proc.returncode, 0, proc.stderr)
        self.assertIn('releaseCompileClasspath', calls[1])
        self.assertIn('releaseRuntimeClasspath', calls[2])
        self.assertIn(':app:compileReleaseKotlin', calls[3])
        self.assertIn(':app:lintRelease', calls[4])
        self.assertIn(':app:assembleRelease', calls[5])
        self.assertTrue(all('-PsqlcipherProbe=false' in call for call in calls[1:]))

    def test_debug_combines_compile_and_lint_but_preserves_assembly_gate(self):
        proc, calls = self.run_gate('debug')
        self.assertEqual(proc.returncode, 0, proc.stderr)
        self.assertEqual(len(calls), 7)
        for index, config in enumerate(('debugCompileClasspath', 'debugRuntimeClasspath',
                                        'debugAndroidTestCompileClasspath', 'debugAndroidTestRuntimeClasspath'), 1):
            self.assertIn(config, calls[index])
        self.assertIn(':app:compileDebugKotlin', calls[5])
        self.assertIn(':app:lintDebug', calls[5])
        self.assertIn(':app:assembleDebugAndroidTest', calls[6])
        self.assertTrue(all('-PacceptanceSandbox=true' in call for call in calls[1:]))

    def test_debug_lint_failure_never_assembles(self):
        self.env['FAIL_LINT'] = '1'
        proc, calls = self.run_gate('debug')
        self.assertNotEqual(proc.returncode, 0)
        self.assertEqual(len(calls), 6)
        self.assertFalse(any(':app:assemble' in call for call in calls))
        self.assertNotIn('Build commands passed', proc.stdout)

    def test_probe_remains_isolated(self):
        proc, calls = self.run_gate('probe')
        self.assertEqual(proc.returncode, 0, proc.stderr)
        self.assertEqual(len(calls), 8)
        self.assertTrue(all('-PacceptanceSandbox=true' in call and '-PsqlcipherProbe=true' in call for call in calls[1:]))
        self.assertIn('debugAndroidTestCompileClasspath', calls[3])
        self.assertIn('debugAndroidTestRuntimeClasspath', calls[4])
        self.assertIn(':app:assembleDebugAndroidTest', calls[7])

    def test_unresolved_dependency_fails_even_if_gradle_exits_zero(self):
        self.env['FAIL_DEP'] = '1'
        proc, calls = self.run_gate('release')
        self.assertNotEqual(proc.returncode, 0)
        self.assertEqual(len(calls), 2)
        self.assertIn('unresolved dependencies', proc.stderr)
        self.assertNotIn('Build commands passed', proc.stdout)

    def test_lint_failure_blocks_assemble(self):
        self.env['FAIL_LINT'] = '1'
        proc, calls = self.run_gate('normal')
        self.assertNotEqual(proc.returncode, 0)
        self.assertEqual(len(calls), 5)
        self.assertNotIn('Build commands passed', proc.stdout)

    def prepare_plugin_failure(self, mode):
        self.env.update(CI='true', GITHUB_ACTIONS='true', PLUGIN_FAILURE=mode)
        original = (self.root / 'gradlew').read_text()
        (self.root / 'gradlew').write_text(original + """
if [[ "$*" == *:app:dependencies* && "$*" == *debugCompileClasspath* ]]; then
    if [[ "$PLUGIN_FAILURE" == persistent || "$*" != *--refresh-dependencies* ]]; then
        echo "could not resolve plugin artifact 'com.android.application:com.android.application.gradle.plugin:9.3.1'"
        exit 1
    fi
fi
""")

    def test_ci_plugin_resolution_gets_one_refresh_then_full_build(self):
        self.prepare_plugin_failure('transient')
        proc, calls = self.run_gate('debug')
        self.assertEqual(proc.returncode, 0, proc.stderr)
        self.assertIn('CI_RECOVERY', proc.stderr)
        self.assertEqual(sum('--refresh-dependencies' in c for c in calls), 1)
        self.assertIn('debugCompileClasspath', calls[1])
        self.assertIn('debugCompileClasspath', calls[2])
        self.assertIn('debugAndroidTestRuntimeClasspath', calls[5])
        self.assertIn(':app:lintDebug', calls[-2])
        self.assertIn(':app:assembleDebugAndroidTest', calls[-1])

    def test_ci_persistent_plugin_resolution_failure_blocks_build(self):
        self.prepare_plugin_failure('persistent')
        proc, calls = self.run_gate('debug')
        self.assertNotEqual(proc.returncode, 0)
        self.assertEqual(len(calls), 3)
        self.assertEqual(sum('--refresh-dependencies' in c for c in calls), 1)
        self.assertFalse(any(':app:assemble' in c for c in calls))

    def test_offline_plugin_failure_never_refreshes(self):
        self.prepare_plugin_failure('persistent')
        proc, calls = self.run_gate('debug', '--offline')
        self.assertNotEqual(proc.returncode, 0)
        self.assertEqual(len(calls), 2)
        self.assertNotIn('--refresh-dependencies', '\n'.join(calls))

    def test_signing_workspace_rejected(self):
        (self.root / 'release.properties').touch()
        proc, calls = self.run_gate('release')
        self.assertEqual(proc.returncode, 2)
        self.assertEqual(calls, [])

    def test_missing_sdk_blocks_all_gradle_calls(self):
        self.env.pop('ANDROID_HOME')
        proc, calls = self.run_gate('normal')
        self.assertEqual(proc.returncode, 2)
        self.assertEqual(calls, [])
        self.assertIn('BLOCKED', proc.stderr)
