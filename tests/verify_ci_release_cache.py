"""Additive Release dependency cache regression; original CI gates remain byte-identical."""
from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[1]


class ReleaseCacheTests(unittest.TestCase):
    def test_release_cache_matches_build_and_precedes_mandatory_review(self):
        self.workflow = (ROOT / ".github/workflows/android-acceptance.yml").read_text(encoding="utf-8")
        final = self.workflow.split("  android-test-apk:\n", 1)[1]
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
        self.assertLess(final.index("bash tests/run_android_release_review.sh"), final.index("sha256sum -c SHA256SUMS.txt"))
        self.assertLess(final.index("sha256sum -c SHA256SUMS.txt"), final.index("actions/upload-artifact@"))


if __name__ == "__main__":
    unittest.main()
