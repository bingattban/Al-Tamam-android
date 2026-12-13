"""Independent synthetic-key tests for the local field signing contract."""
import hashlib
import os
from pathlib import Path
import subprocess
import tempfile
import unittest

from build_local_field_signed_pair import FIELD_NAMES, validate_key

ROOT = Path(__file__).resolve().parents[1]


class FieldSignerContract(unittest.TestCase):
    def test_external_synthetic_key_and_independent_pins(self):
        with tempfile.TemporaryDirectory() as tmp:
            base = Path(tmp)
            root = base / "source"
            root.mkdir()
            key = base / "fixture.p12"
            password = "fixture-only-123"
            env = dict(os.environ)
            for name in ("KEYSTORE_FILE", "KEYSTORE_PASSWORD", "KEY_ALIAS", "KEY_PASSWORD",
                         "KEYSTORE_BASE64", "ALTAMAM_SIGNED_RELEASE"):
                env.pop(name, None)
            env.update(dict(zip(FIELD_NAMES, (str(key), password, "fixture", password))))
            subprocess.run(["keytool", "-genkeypair", "-alias", "fixture", "-keyalg", "RSA",
                            "-keysize", "2048", "-validity", "2", "-dname", "CN=Test",
                            "-storetype", "PKCS12", "-keystore", str(key),
                            "-storepass:env", FIELD_NAMES[1]], env=env,
                           capture_output=True, check=True, timeout=30)
            cert = subprocess.run(["keytool", "-exportcert", "-alias", "fixture",
                                   "-keystore", str(key), "-storepass:env", FIELD_NAMES[1]],
                                  env=env, capture_output=True, check=True, timeout=30).stdout
            pin = hashlib.sha256(cert).hexdigest()
            other = "0" * 64
            self.assertEqual(validate_key(root, env, pin, other), pin)
            for altered, field, production in (
                (env, pin, pin), (env, other, pin), (env, "", other),
                (dict(env, KEYSTORE_BASE64="forbidden"), pin, other),
                (dict(env, ALTAMAM_FIELD_KEY_PASSWORD=""), pin, other),
                (dict(env, ALTAMAM_FIELD_KEYSTORE_FILE=str(root / "local.p12")), pin, other),
            ):
                with self.subTest(field=field, production=production), self.assertRaises(ValueError):
                    validate_key(root, altered, field, production)
            (root / "release.properties").write_text("fixture")
            with self.assertRaises(ValueError):
                validate_key(root, env, pin, other)

    def test_gradle_isolation_and_no_ci_secret_injection(self):
        gradle = (ROOT / "app/build.gradle.kts").read_text()
        self.assertIn('create("fieldPreview")', gradle)
        self.assertRegex(gradle, r'if \(fieldSigning\)\s*\{\s*buildTypes\.getByName\("debug"\)\.signingConfig = signingConfigs\.getByName\("fieldPreview"\)\s*\}')
        self.assertRegex(gradle, r'debug\s*\{\s*if \(acceptanceSandbox\) applicationIdSuffix = "\.acceptance"\s*\}')
        self.assertEqual(gradle.count("applicationIdSuffix"), 1)
        self.assertEqual(gradle.count('signingConfigs.getByName("fieldPreview")'), 1)
        self.assertIn('if (fieldSigning) variant.enable = false', gradle)
        self.assertIn('require(fieldVersion != null && acceptanceSandbox && !sqlcipherProbe && !cloudPilot', gradle)
        self.assertIn('listOf("CI", "GITHUB_ACTIONS", "KEYSTORE_BASE64")', gradle)
        for path in (ROOT / ".github/workflows").glob("*.yml"):
            self.assertNotIn("secrets.ALTAMAM_FIELD_", path.read_text())
        script = (ROOT / "tests/build_local_field_signed_pair.py").read_text()
        self.assertLess(script.index("pin = validate_key"), script.index('":app:assembleDebug"'))
        self.assertIn('"--no-daemon", "--no-build-cache"', script)
        self.assertIn("NOT_ACCEPTED.txt", script)
        self.assertNotIn("adb install", script)


if __name__ == "__main__":
    unittest.main()
