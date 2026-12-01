"""Static regression checks for the CI dependency gate; not a CI execution."""
from pathlib import Path
import unittest
import re
from check_instrumentation_result import STAGES, accepted

ROOT = Path(__file__).resolve().parents[1]


class CiPublishGateTests(unittest.TestCase):
    def setUp(self):
        self.workflow = (ROOT / '.github/workflows/android-acceptance.yml').read_text()
        self.script = (ROOT / 'tests/run_android_ci.sh').read_text()

    def test_parallel_gates_and_required_publish_dependencies(self):
        core = self.workflow.split('  android-core:\n', 1)[1].split('  postgres-acceptance:\n', 1)[0]
        cloud = self.workflow.split('  postgres-acceptance:\n', 1)[1].split('  android-build:\n', 1)[0]
        final = self.workflow.split('  android-test-apk:\n', 1)[1]
        self.assertIn('bash tests/run_f_phase_checks.sh', core)
        self.assertNotIn('needs:', core + cloud)
        self.assertIn('uses: ./.github/workflows/cloud-acceptance.yml', cloud)
        self.assertIn('needs: android-build', final)
        self.assertIn('needs: [android-core, postgres-acceptance]', self.workflow.split('  android-build:\n',1)[1].split('  android-device:\n',1)[0])
        self.assertLess(final.index('ci_parallel_evidence.py aggregate'), final.index('bash tests/run_android_release_review.sh'))
        # The final runner has its own Gradle home; use the identical pinned
        # dependency-cache policy as the successful build runner.
        build = self.workflow.split('  android-build:\n', 1)[1].split('  android-device:\n', 1)[0]
        build_cache = build.split('      - name: Restore Gradle dependencies and wrapper\n', 1)[1].split('      - name:', 1)[0]
        release_cache = final.split('      - name: Restore Gradle dependencies and wrapper for Release\n', 1)[1].split('      - name:', 1)[0]
        self.assertEqual(release_cache, build_cache)
        self.assertIn('uses: gradle/actions/setup-gradle@017a9effdb900e5b5b2fddfb590a105619dca3c3', release_cache)
        self.assertIn("cache-read-only: ${{ github.ref != 'refs/heads/main' }}", release_cache)
        self.assertIn('cache-disabled: ${{ inputs.cold_cache == true }}', release_cache)
        self.assertIn('caches/build-cache-1', release_cache)
        self.assertNotIn('if:', release_cache)
        self.assertLess(final.index('ci_parallel_evidence.py aggregate'), final.index('Restore Gradle dependencies and wrapper for Release'))
        self.assertLess(final.index('Restore Gradle dependencies and wrapper for Release'), final.index('bash tests/run_android_release_review.sh'))
        self.assertLess(final.index('bash tests/run_android_release_review.sh'), final.index('sha256sum -c SHA256SUMS.txt'))
        self.assertIn('needs: android-build', self.workflow.split('  android-device:\n', 1)[1].split('  android-test-apk:\n', 1)[0])
        self.assertIn('actions: read', final)
        self.assertIn('run: python3 tests/wait_ci_gates.py', final)
        self.assertLess(final.index('run: python3 tests/wait_ci_gates.py'), final.index('python3 tests/ci_parallel_evidence.py aggregate'))
        self.assertLess(final.index('python3 tests/ci_parallel_evidence.py aggregate'), final.index('sha256sum -c SHA256SUMS.txt'))
        self.assertLess(final.index('python3 tests/ci_parallel_evidence.py prepare-pr'), final.index('sha256sum -c SHA256SUMS.txt'))
        self.assertLess(final.index('run: python3 tests/wait_ci_gates.py'), final.index('actions/upload-artifact@'))
        self.assertIn('if: ${{ success() }}', final)
        self.assertEqual(self.workflow.count('actions/upload-artifact@'), 3)
        self.assertIn('python3 tests/ci_parallel_evidence.py aggregate', final)
        self.assertLess(final.index('python3 tests/ci_parallel_evidence.py aggregate'), final.index('actions/upload-artifact@'))
        self.assertNotIn('upload-artifact', core + cloud)
        self.assertLess(final.index('bash tests/run_android_ci.sh'), final.index('sha256sum -c SHA256SUMS.txt'))
        self.assertLess(final.index('sha256sum -c SHA256SUMS.txt'), final.index('actions/upload-artifact@'))

    def test_no_failure_bypass_or_privileged_trigger(self):
        for text in ('continue-on-error', 'always()', 'pull_request_target', 'secrets.', 'permissions: write-all'):
            self.assertNotIn(text, self.workflow)
        self.assertIn('permissions:\n  contents: read', self.workflow)
        self.assertEqual(self.workflow.count('persist-credentials: false'), 4)
        self.assertIn('pull_request:', self.workflow)
        self.assertIn('workflow_dispatch:', self.workflow)

    def test_all_source_changes_trigger_and_artifact_has_commit_provenance(self):
        self.assertNotIn('paths:', self.workflow)
        self.assertIn('branches: [main]', self.workflow)
        self.assertNotIn("'test-phase*'", self.workflow)
        self.assertIn('pull_request:', self.workflow)
        self.assertIn('workflow_dispatch:', self.workflow)
        self.assertIn('GITHUB_SHA:?Commit identity required', self.script)
        self.assertIn('[[ "$(git rev-parse HEAD)" == "$GITHUB_SHA" ]]', self.script)
        self.assertLess(self.script.index('app_digest=$(sha256sum'), self.script.index('adb install "$app"'))
        self.assertIn('== "$app_digest"', self.script)
        self.assertIn('SOURCE_COMMIT.txt', self.script)
        self.assertIn('test "$(cat SOURCE_COMMIT.txt)" = "$GITHUB_SHA"', self.workflow)

    def test_device_success_required_before_artifact_creation(self):
        for marker in ('python3 tests/check_instrumentation_result.py "$log"', "grep -Fc 'PASS: fresh V8, corruption preservation'", "grep -Ec '^INSTRUMENTATION_CODE: -1[[:space:]]*$'", 'INSTRUMENTATION_ABORTED', 'Stale artifact directory forbidden'):
            self.assertIn(marker, self.script)
            self.assertLess(self.script.index(marker), self.script.index('cp "$app" "$out/'))
        self.assertIn('sha256sum Al-Tamam-V8-acceptance-debug.apk > SHA256SUMS.txt', self.script)


    def test_instrumentation_requires_every_named_stage_and_redacted_failure(self):
        runner = (ROOT / 'app/src/androidTest/java/com/altamam/app/FoundationInstrumentation.kt').read_text()
        self.assertEqual(tuple(re.findall(r'runCheck\("[^"]+", "([a-z-]+)"\)', runner)), STAGES)
        self.assertNotIn('e.message', runner)
        self.assertIn('e.stackTrace.firstOrNull', runner)
        self.assertIn('action()\n        completed.add(stageName)', runner)
        self.assertIn('sendStatus(1,', runner)
        start = ['INSTRUMENTATION_STATUS: altamam_stage=' + stage for stage in STAGES]
        done = ['PASS_STAGE: ' + stage for stage in STAGES]
        terminal = ['PASS: fresh V8, corruption preservation', 'INSTRUMENTATION_CODE: -1']
        self.assertTrue(accepted('\n'.join(start + done + terminal)))
        for lines in (start[:-1] + done + terminal, start + done[:-1] + terminal,
                      start + done + [done[0]] + terminal, start + done[::-1] + terminal,
                      start + done + terminal + ['FAIL: stage=sync-keystore'],
                      start + done + terminal[:-1] + ['INSTRUMENTATION_CODE: 0'],
                      start + done + terminal + [terminal[-1]], start + terminal + done,
                      ['PASS: fresh V8, corruption preservation', 'INSTRUMENTATION_CODE: -1']):
            self.assertFalse(accepted('\n'.join(lines)))


if __name__ == '__main__':
    unittest.main()
