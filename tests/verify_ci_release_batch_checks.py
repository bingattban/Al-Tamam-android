"""Additive regression checks for the CI-only unsigned Release fast path."""
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[1]


class ReleaseBatchChecks(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        (self.root / 'tests').mkdir()
        for name in ('run_android_build_checks.sh', 'check_build_integrity.py',
                     'ci_release_dependency_reports.gradle'):
            shutil.copyfile(ROOT / 'tests' / name, self.root / 'tests' / name)
        shutil.copytree(ROOT / 'gradle/wrapper', self.root / 'gradle/wrapper')
        self.calls = self.root / 'calls.log'
        (self.root / 'gradlew').write_text("""#!/bin/bash
printf '%s\\n' "$*" >> "$CALLS"
if [[ "$*" == *:app:ciReleaseDependencies* ]]; then
    for c in releaseCompileClasspath releaseRuntimeClasspath; do
        [[ "$OMIT" == "$c" ]] || echo "$c - dependency report"
        if [[ "$DUPLICATE" == "$c" ]]; then echo "$c - dependency report"; fi
    done
    if [[ "$FAILED" == 1 ]]; then echo 'dependency:1 FAILED'; fi
    if [[ "$REPORT_RC" != 0 ]]; then exit "$REPORT_RC"; fi
fi
if [[ "$*" == *:app:compileReleaseKotlin* && "$COMPILE_RC" != 0 ]]; then exit "$COMPILE_RC"; fi
if [[ "$*" == *:app:lintRelease* && "$LINT_RC" != 0 ]]; then exit "$LINT_RC"; fi
if [[ "$*" == *:app:assembleRelease* && "$ASSEMBLE_RC" != 0 ]]; then exit "$ASSEMBLE_RC"; fi
exit 0
""")
        self.env = dict(os.environ, CALLS=str(self.calls), ANDROID_HOME=str(self.root / 'sdk'),
                        TMPDIR=self.temp.name, CI='true', GITHUB_ACTIONS='true',
                        CI_BATCH_RELEASE_CHECKS='true', OMIT='', DUPLICATE='', FAILED='0',
                        REPORT_RC='0', COMPILE_RC='0', LINT_RC='0', ASSEMBLE_RC='0')
        self.env.pop('ANDROID_SDK_ROOT', None)

    def run_build(self, mode='release', extra=(), **overrides):
        self.calls.unlink(missing_ok=True)
        result = subprocess.run(['bash', str(self.root / 'tests/run_android_build_checks.sh'),
                                 mode, *extra], env=dict(self.env, **overrides),
                                capture_output=True, text=True, timeout=20)
        return result, self.calls.read_text().splitlines() if self.calls.exists() else []

    def test_batch_keeps_all_tasks_in_four_calls(self):
        result, calls = self.run_build()
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertEqual(len(calls), 4)
        self.assertIn('CI_RELEASE_CHECK_MODE: batch', result.stdout)
        self.assertIn('--version', calls[0])
        self.assertIn(':app:ciReleaseDependencies', calls[1])
        self.assertIn('--init-script tests/ci_release_dependency_reports.gradle', calls[1])
        self.assertIn(':app:compileReleaseKotlin', calls[2])
        self.assertIn(':app:lintRelease', calls[2])
        self.assertNotIn(':app:assembleRelease', calls[2])
        self.assertIn(':app:assembleRelease', calls[3])
        self.assertTrue(all('-PacceptanceSandbox=false' in line and '-PsqlcipherProbe=false' in line for line in calls[1:]))
        self.assertTrue(all('--no-build-cache' in line and '--no-configuration-cache' in line for line in calls))

    def test_both_reports_required_exactly_once_and_resolved(self):
        for overrides in ({'OMIT':'releaseCompileClasspath'}, {'OMIT':'releaseRuntimeClasspath'},
                          {'DUPLICATE':'releaseCompileClasspath'}, {'DUPLICATE':'releaseRuntimeClasspath'},
                          {'FAILED':'1'}, {'REPORT_RC':'1'}):
            with self.subTest(overrides=overrides):
                result, calls = self.run_build(**overrides)
                self.assertNotEqual(result.returncode, 0)
                self.assertEqual(len(calls), 2)
                self.assertNotIn('Build commands passed', result.stdout)

    def test_compile_or_lint_failure_blocks_assembly(self):
        for key in ('COMPILE_RC', 'LINT_RC'):
            with self.subTest(key=key):
                result, calls = self.run_build(**{key:'1'})
                self.assertNotEqual(result.returncode, 0)
                self.assertEqual(len(calls), 3)
                self.assertFalse(any(':app:assembleRelease' in line for line in calls))
                self.assertNotIn('Build commands passed', result.stdout)

    def test_assembly_failure_does_not_grant_success(self):
        result, calls = self.run_build(ASSEMBLE_RC='1')
        self.assertNotEqual(result.returncode, 0)
        self.assertEqual(len(calls), 4)
        self.assertNotIn('Build commands passed', result.stdout)

    def test_baseline_local_and_offline_are_unchanged(self):
        cases = [({}, {'CI_BATCH_RELEASE_CHECKS':'false'}),
                 ({}, {'CI':'false'}), ({}, {'GITHUB_ACTIONS':'false'}),
                 ({'extra':('--offline',)}, {})]
        for options, overrides in cases:
            with self.subTest(options=options, overrides=overrides):
                result, calls = self.run_build(**options, **overrides)
                self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
                self.assertEqual(len(calls), 6)
                self.assertIn('releaseCompileClasspath', calls[1])
                self.assertIn('releaseRuntimeClasspath', calls[2])
                self.assertIn(':app:compileReleaseKotlin', calls[3])
                self.assertIn(':app:lintRelease', calls[4])
                self.assertIn(':app:assembleRelease', calls[5])
                self.assertNotIn('ciReleaseDependencies', '\n'.join(calls))
        result, calls = self.run_build('normal')
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertEqual(len(calls), 6)
        self.assertNotIn('ciReleaseDependencies', '\n'.join(calls))

    def test_release_task_and_publication_order(self):
        gradle = (ROOT / 'tests/ci_release_dependency_reports.gradle').read_text()
        self.assertIn('DependencyReportTask', gradle)
        self.assertIn('report.setConfigurations', gradle)
        for config in ('releaseCompileClasspath', 'releaseRuntimeClasspath'):
            self.assertEqual(gradle.count(config), 1)
        self.assertNotIn('debugCompileClasspath', gradle)
        workflow = (ROOT / '.github/workflows/android-acceptance.yml').read_text()
        final = workflow.split('  android-test-apk:\n', 1)[1]
        order = ['wait_ci_gates.py --parallel', 'ci_parallel_evidence.py aggregate',
                 'CI_BATCH_RELEASE_CHECKS:', 'bash tests/run_android_release_review.sh',
                 'sha256sum -c SHA256SUMS.txt', 'Publish test APK only after all gates succeed']
        self.assertEqual([final.index(x) for x in order], sorted(final.index(x) for x in order))
        self.assertIn('CI_BATCH_RELEASE_CHECKS: ${{ inputs.separate_dependency_reports != true }}', final)


if __name__ == '__main__':
    unittest.main()
