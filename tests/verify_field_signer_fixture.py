"""Fail-closed context regression checks for disposable signing build."""
from pathlib import Path
import unittest

from run_field_signer_fixture import require_context
from build_local_field_signed_pair import FIELD_NAMES, PRODUCTION_NAMES

ROOT = Path(__file__).resolve().parents[1]
REF = "refs/pull/179/merge"
CONTEXT = {
    "CI": "true", "GITHUB_ACTIONS": "true", "GITHUB_EVENT_NAME": "pull_request",
    "GITHUB_REPOSITORY": "bingattban/Al-Tamam-android", "GITHUB_REF": REF,
    "GITHUB_WORKFLOW_REF":
        "bingattban/Al-Tamam-android/.github/workflows/field-signer-fixture.yml@" + REF,
}


class FieldSignerFixture(unittest.TestCase):
    def test_only_dedicated_pull_request_context(self):
        require_context(CONTEXT)
        for key in CONTEXT:
            for wrong in ("", "other"):
                with self.subTest(key=key, wrong=wrong), self.assertRaises(ValueError):
                    require_context(dict(CONTEXT, **{key: wrong}))
        for name in (*FIELD_NAMES, *PRODUCTION_NAMES, "ALTAMAM_FIELD_SIGNING", "ALTAMAM_FIELD_FIXTURE"):
            with self.subTest(name=name), self.assertRaises(ValueError):
                require_context(dict(CONTEXT, **{name: "unexpected"}))

    def test_fixture_no_secrets_or_publish_and_protected_debug(self):
        workflow = (ROOT / ".github/workflows/field-signer-fixture.yml").read_text()
        gradle = (ROOT / "app/build.gradle.kts").read_text()
        runner = (ROOT / "tests/run_field_signer_fixture.py").read_text()
        for marker in ("pull_request:", "contents: read", "persist-credentials: false",
                       "cache-read-only: true", "python3 tests/run_field_signer_fixture.py"):
            self.assertIn(marker, workflow)
        for marker in ("secrets.", "pull_request_target", "workflow_run:", "upload-artifact",
                       "continue-on-error", "permissions: write-all"):
            self.assertNotIn(marker, workflow)
        self.assertIn('Regex("refs/pull/[1-9][0-9]*/merge").matches(fixtureRef)', gradle)
        self.assertIn('fieldFile.name == "field-fixture.p12"', gradle)
        self.assertIn('if (fieldSigning) variant.enable = false', gradle)
        self.assertRegex(gradle, r'debug\s*\{\s*if \(acceptanceSandbox\) applicationIdSuffix = "\.acceptance"\s*\}')
        self.assertIn('secrets.token_hex(24)', runner)
        self.assertIn('TemporaryDirectory(prefix="altamam-field-fixture-"', runner)
        self.assertIn('compare(old, new, pin) != (2, 3)', runner)
        self.assertIn("NOT_ACCEPTED", runner)
        self.assertNotIn("adb install", runner)


if __name__ == "__main__":
    unittest.main()
