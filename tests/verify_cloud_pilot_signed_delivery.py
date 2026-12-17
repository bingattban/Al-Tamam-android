import hashlib
import json
from pathlib import Path
import subprocess
import sys
from tempfile import TemporaryDirectory
from types import SimpleNamespace
import unittest
from unittest.mock import patch
import zipfile

ROOT = Path(__file__).resolve().parents[1]
SCRIPT = ROOT / "server/review_cloud_pilot_signed_delivery.py"
SOURCE = "a" * 40
SIGNER = "b" * 64
APK = "Al-Tamam-Cloud-Pilot-debug.apk"


def sha(data):
    return hashlib.sha256(data).hexdigest()


class SignedDeliveryReview(unittest.TestCase):
    def setUp(self):
        self.folder = TemporaryDirectory()
        self.addCleanup(self.folder.cleanup)
        self.root = Path(self.folder.name)
        self.archive = self.root / "pilot.zip"
        self.sdk = self.root / "sdk"
        self.tool = self.sdk / "build-tools/36.0.0/apksigner"
        self.tool.parent.mkdir(parents=True)
        self.apk = b"synthetic APK fixture only"
        source = (SOURCE + "\n").encode()
        with zipfile.ZipFile(self.archive, "w") as bundle:
            bundle.writestr(APK, self.apk)
            bundle.writestr("SOURCE_COMMIT.txt", source)
            bundle.writestr("SHA256SUMS", f"{sha(self.apk)}  {APK}\n{sha(source)}  SOURCE_COMMIT.txt\n")
        self.archive_digest = sha(self.archive.read_bytes())
        self.fake_tool()

    def fake_tool(self, signer=SIGNER, exit_code=0, extra=""):
        # Simulated SDK tool: no genuine signature validation is claimed by this test.
        self.tool.write_text("#!" + sys.executable + "\n"
            + "import sys\nfrom pathlib import Path\n"
            + "assert sys.argv[1:3] == ['verify', '--print-certs']\n"
            + "assert Path(sys.argv[3]).read_bytes() == " + repr(self.apk) + "\n"
            + "print(" + repr("Signer #1 certificate SHA-256 digest: " + signer) + ")\n"
            + "print(" + repr(extra) + ")\n"
            + "sys.exit(" + str(exit_code) + ")\n", encoding="utf-8")
        self.tool.chmod(0o700)

    def run_cli(self, source=SOURCE, archive_digest=None, signer=SIGNER):
        return subprocess.run([sys.executable, str(SCRIPT), str(self.archive),
            "--expected-source", source, "--expected-archive-sha256",
            self.archive_digest if archive_digest is None else archive_digest,
            "--expected-signer-sha256", signer, "--android-sdk", str(self.sdk)],
            capture_output=True, text=True, timeout=15, check=False)

    def assert_rejected(self, result):
        self.assertEqual(result.returncode, 1)
        self.assertEqual(result.stdout, "")
        self.assertEqual(result.stderr.strip(), "CLOUD_PILOT_OFFLINE_SIGNATURE_REJECTED")

    def test_matches_exact_apk_and_never_grants_approval(self):
        result = self.run_cli()
        self.assertEqual(result.returncode, 0, result.stderr)
        evidence = json.loads(result.stdout)
        self.assertEqual(evidence["apk_sha256"], sha(self.apk))
        self.assertEqual(evidence["signer_cert_sha256"], SIGNER)
        self.assertEqual(evidence["source_commit"], SOURCE)
        self.assertFalse(evidence["independent_phone_evidence_verified"])
        self.assertFalse(evidence["field_approved"])
        # The local signing tool must reject the old shared package and all
        # non-pilot APK identities before asking the operator for a password.
        sys.path.insert(0, str(ROOT / "server"))
        try:
            from sign_cloud_pilot_locally import check_pilot_identity, verify_previous
            badging = ("package: name='com.altamam.app.cloudpilot' versionCode='1' versionName='1.0'\n"
                       "uses-permission: name='android.permission.INTERNET'\n"
                       "uses-permission: name='android.permission.ACCESS_NETWORK_STATE'\n"
                       "launchable-activity: name='com.altamam.app.pilot.CloudPilotActivity'\n")
            check_pilot_identity(badging)
            for invalid in (
                badging.replace("com.altamam.app.cloudpilot", "com.altamam.app.acceptance"),
                badging.replace("com.altamam.app.cloudpilot", "com.altamam.app"),
                badging.replace("android.permission.INTERNET", "android.permission.RECEIVE_BOOT_COMPLETED"),
                badging + "launchable-activity: name='com.altamam.app.ui.LoginActivity'\n",
                badging + "package: name='com.altamam.app.cloudpilot'\n",
            ):
                with self.assertRaises(ValueError):
                    check_pilot_identity(invalid)
            # The prior signed APK must match independently retained bytes,
            # the enrolled certificate and a strictly older actual version.
            prior = self.root / "prior.apk"
            prior.write_bytes(self.apk)
            args = SimpleNamespace(previous_apk=prior, previous_apk_sha256=sha(self.apk),
                                   pilot_cert=SIGNER)
            newer = badging.replace("versionCode='1'", "versionCode='84'")
            signature = ("Signer #1 certificate SHA-256 digest: " + SIGNER + "\n").encode()
            def inspect(command):
                self.assertEqual(Path(command[-1]).read_bytes(), self.apk)
                return signature if command[1] == "verify" else badging.encode()
            with TemporaryDirectory() as folder, patch("sign_cloud_pilot_locally.run", side_effect=inspect):
                verify_previous(args, folder, "apksigner", "aapt2", newer)
            with TemporaryDirectory() as folder, patch("sign_cloud_pilot_locally.run", side_effect=inspect):
                with self.assertRaises(ValueError):
                    verify_previous(args, folder, "apksigner", "aapt2", badging)
            with TemporaryDirectory() as folder, patch("sign_cloud_pilot_locally.run", return_value=signature.replace(SIGNER.encode(), b"c" * 64)):
                with self.assertRaises(ValueError):
                    verify_previous(args, folder, "apksigner", "aapt2", newer)
            args.previous_apk_sha256 = "d" * 64
            with TemporaryDirectory() as folder, patch("sign_cloud_pilot_locally.run") as tool:
                with self.assertRaises(ValueError):
                    verify_previous(args, folder, "apksigner", "aapt2", newer)
                tool.assert_not_called()
        finally:
            sys.path.pop(0)

    def test_wrong_source_or_archive_digest_rejected(self):
        self.assert_rejected(self.run_cli(source="c" * 40))
        self.assert_rejected(self.run_cli(archive_digest="d" * 64))

    def test_wrong_or_invalid_signer_rejected(self):
        self.assert_rejected(self.run_cli(signer="c" * 64))
        self.assert_rejected(self.run_cli(signer="bad"))

    def test_failed_tool_rejects_even_matching_fingerprint(self):
        self.fake_tool(exit_code=1)
        self.assert_rejected(self.run_cli())

    def test_multiple_signers_rejected_without_raw_output(self):
        self.fake_tool(extra="Signer #2 certificate SHA-256 digest: " + SIGNER)
        self.assert_rejected(self.run_cli())

    def test_missing_tool_and_tampered_archive_rejected(self):
        self.tool.unlink()
        self.assert_rejected(self.run_cli())
        self.fake_tool()
        with self.archive.open("ab") as stream:
            stream.write(b"tampered")
        self.assert_rejected(self.run_cli())


if __name__ == "__main__":
    unittest.main()
