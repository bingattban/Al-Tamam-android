"""Additive checks for official signing; no repository secrets are used in tests."""
import hashlib
import os
from pathlib import Path
import subprocess
import tempfile
import unittest
import zipfile

ROOT = Path(__file__).resolve().parents[1]


class OfficialSigningTests(unittest.TestCase):
    def test_gradle_explicit_opt_in_and_local_fallback(self):
        text = (ROOT / 'app/build.gradle.kts').read_text()
        self.assertIn('providers.environmentVariable("ALTAMAM_SIGNED_RELEASE").orNull == "true"', text)
        self.assertIn('if (officialSigning) providers.environmentVariable(envName).orNull', text)
        self.assertIn('else keystoreProps.getProperty(key)', text)
        for prop, env in (('storeFile', 'KEYSTORE_FILE'), ('storePassword', 'KEYSTORE_PASSWORD'),
                          ('keyAlias', 'KEY_ALIAS'), ('keyPassword', 'KEY_PASSWORD')):
            self.assertIn(f'"{prop}" to "{env}"', text)
            self.assertIn(f'signingValues.getValue("{prop}")!!', text)
        self.assertIn('require(hasValidSigningProps)', text)
        self.assertIn('signingConfig = signingConfigs.getByName("release")', text)
        self.assertIn('debug {', text)

    def test_secrets_are_exclusive_to_trusted_release_step(self):
        workflow = (ROOT / '.github/workflows/android-signed-release.yml').read_text()
        acceptance = (ROOT / '.github/workflows/android-acceptance.yml').read_text()
        for guard in ("workflow_run:", "types: [completed]", "branches: [main]",
                      "conclusion == 'success'", "event == 'push'", "head_branch == 'main'",
                      "head_repository.full_name == github.repository",
                      "head_sha == github.sha", "path == '.github/workflows/android-acceptance.yml'",
                      "ref: ${{ github.event.workflow_run.head_sha }}",
                      "persist-credentials: false", "contents: read", "cache-read-only: true"):
            self.assertIn(guard, workflow)
        for unsafe in ('pull_request:', 'pull_request_target:', 'workflow_dispatch:',
                       'continue-on-error', 'actions/download-artifact', 'permissions: write-all'):
            self.assertNotIn(unsafe, workflow)
        step = workflow.split('      - name: Build and verify official APK and AAB\n', 1)[1].split('      - name:', 1)[0]
        for name in ('KEYSTORE_BASE64', 'KEYSTORE_PASSWORD', 'KEY_ALIAS', 'KEY_PASSWORD'):
            reference = 'secrets.' + name
            self.assertIn(reference, step)
            self.assertEqual(workflow.count(reference), 1)
            self.assertNotIn(reference, acceptance)
        self.assertLess(workflow.index('test "$ACCEPTED_SHA" = "$GITHUB_SHA"'), workflow.index('secrets.KEYSTORE_BASE64'))
        self.assertLess(workflow.index('bash tests/build_official_signed_release.sh'), workflow.index('actions/upload-artifact@'))
        self.assertIn('if: ${{ success() }}', workflow)
        self.assertIn('runner.temp }}/altamam-official-release/', workflow)
        self.assertIn('bash tests/run_android_release_review.sh', acceptance)

    def test_key_lifecycle_and_artifact_guards(self):
        script = (ROOT / 'tests/build_official_signed_release.sh').read_text()
        for marker in ('umask 077', 'mktemp -d "$RUNNER_TEMP/altamam-signing.XXXXXXXX"',
                       'bingattban.keystore', 'base64 --decode', 'chmod 600',
                       'trap \'rm -rf -- "$private_dir"\' EXIT', 'unset KEYSTORE_BASE64',
                       '--no-daemon --no-build-cache --no-configuration-cache',
                       ':app:assembleRelease :app:bundleRelease', 'verify --print-certs',
                       'java tests/VerifySignedBundle.java', 'sha256sum -c SHA256SUMS.txt'):
            self.assertIn(marker, script)
        self.assertLess(script.index('unset KEYSTORE_BASE64'), script.index('bash ./gradlew'))
        self.assertLess(script.index('unset KEYSTORE_FILE KEYSTORE_PASSWORD'), script.index('mkdir "$out"'))
        self.assertLess(script.index('java tests/VerifySignedBundle.java'), script.index('mkdir "$out"'))
        self.assertNotIn('set -x', script)
        self.assertTrue({'*.keystore', '*.jks', 'keystore.properties', 'release.properties'}
                        <= set((ROOT / '.gitignore').read_text().splitlines()))
        if (ROOT / '.git').exists():
            tracked = subprocess.check_output(['git', '-C', str(ROOT), 'ls-files', '-z']).decode().split('\0')
            self.assertFalse(any(Path(p).name.lower() == 'keystore.properties' for p in tracked if p))

    def test_bundle_verifier_rejects_unsigned_wrong_certificate_and_tampering(self):
        # Disposable synthetic signing key only, never the production keystore.
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            key = root / 'fixture.p12'
            bundle = root / 'fixture.aab'
            env = dict(os.environ, FIXTURE_PASSWORD='fixture-only-123')
            def run(*cmd):
                return subprocess.run(cmd, env=env, capture_output=True, timeout=30)
            def verify(digest):
                return run('java', str(ROOT / 'tests/VerifySignedBundle.java'), str(bundle), digest)
            with zipfile.ZipFile(bundle, 'w') as archive:
                archive.writestr('base/manifest/AndroidManifest.xml', b'fixture')
                archive.writestr('base/dex/classes.dex', b'fixture code')
            self.assertNotEqual(verify('0' * 64).returncode, 0)
            self.assertEqual(run('keytool', '-genkeypair', '-alias', 'fixture', '-keyalg', 'RSA',
                                 '-keysize', '2048', '-validity', '2', '-dname', 'CN=Fixture',
                                 '-storetype', 'PKCS12', '-keystore', str(key),
                                 '-storepass:env', 'FIXTURE_PASSWORD').returncode, 0)
            cert = run('keytool', '-exportcert', '-alias', 'fixture', '-keystore', str(key),
                       '-storepass:env', 'FIXTURE_PASSWORD')
            self.assertEqual(cert.returncode, 0)
            digest = hashlib.sha256(cert.stdout).hexdigest()
            self.assertEqual(run('jarsigner', '-keystore', str(key), '-storepass:env', 'FIXTURE_PASSWORD',
                                 str(bundle), 'fixture').returncode, 0)
            result = verify(digest)
            self.assertEqual(result.returncode, 0, result.stderr.decode())
            self.assertNotEqual(verify('0' * 64).returncode, 0)
            with zipfile.ZipFile(bundle, 'a') as archive:
                archive.writestr('base/assets/unsigned.txt', b'tampering')
            self.assertNotEqual(verify(digest).returncode, 0)


if __name__ == '__main__':
    unittest.main()
