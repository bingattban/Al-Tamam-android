import hashlib
import json
from pathlib import Path
import subprocess
import sys
from tempfile import TemporaryDirectory
import unittest
import zipfile

ROOT = Path(__file__).resolve().parents[1]
SCRIPT = ROOT / "server/review_cloud_pilot_phone_delivery.py"
SOURCE = "a" * 40
APK_NAME = "Al-Tamam-Cloud-Pilot-debug.apk"


def sha(data):
    return hashlib.sha256(data).hexdigest()


class PhoneDeliveryReview(unittest.TestCase):
    def setUp(self):
        self.folder = TemporaryDirectory()
        self.addCleanup(self.folder.cleanup)
        self.archive = Path(self.folder.name) / "pilot.zip"
        self.report = Path(self.folder.name) / "report.json"
        self.apk = b"synthetic fixture only, not an installable APK"
        self.write_archive()

    def write_archive(self, extra=False, bad_manifest=False):
        source = (SOURCE + "\n").encode("ascii")
        sums = (f"{sha(self.apk)}  {APK_NAME}\n{sha(source)}  SOURCE_COMMIT.txt\n").encode("ascii")
        with zipfile.ZipFile(self.archive, "w") as bundle:
            bundle.writestr(APK_NAME, self.apk)
            bundle.writestr("SOURCE_COMMIT.txt", source)
            bundle.writestr("SHA256SUMS", b"bad" if bad_manifest else sums)
            if extra:
                bundle.writestr("private.txt", "SECRET_VALUE")
        self.digest = sha(self.archive.read_bytes())

    def run_cli(self, *args, source=SOURCE, digest=None):
        return subprocess.run(
            [sys.executable, str(SCRIPT), str(self.archive), "--expected-source", source,
             "--expected-archive-sha256", self.digest if digest is None else digest, *args],
            capture_output=True, text=True, timeout=15, check=False)

    def make_report(self, complete=False):
        result = self.run_cli("--template")
        self.assertEqual(result.returncode, 0, result.stderr)
        report = json.loads(result.stdout)
        if complete:
            for cases in report["roles"].values():
                for case in cases:
                    cases[case] = "pass"
        self.report.write_text(json.dumps(report), encoding="utf-8")
        return report

    def test_template_uses_verified_inner_digest_and_has_no_passes(self):
        report = self.make_report()
        self.assertEqual(report["source_commit"], SOURCE)
        self.assertEqual(report["apk_sha256"], sha(self.apk))
        self.assertNotEqual(report["apk_sha256"], self.digest)
        self.assertEqual(sum(len(cases) for cases in report["roles"].values()), 60)
        self.assertTrue(all(state == "not_run" for cases in report["roles"].values()
                            for state in cases.values()))

    def test_review_reports_incomplete_and_complete_without_approval(self):
        self.make_report()
        incomplete = self.run_cli("--report", str(self.report))
        self.assertEqual(incomplete.returncode, 1)
        self.assertEqual(json.loads(incomplete.stdout)["counts"]["not_run"], 60)
        self.make_report(complete=True)
        complete = self.run_cli("--report", str(self.report))
        self.assertEqual(complete.returncode, 0)
        result = json.loads(complete.stdout)
        self.assertEqual(result["counts"]["pass"], 60)
        self.assertFalse(result["independent_evidence_verified"])
        self.assertFalse(result["field_approved"])

    def test_wrong_source_or_zip_digest_rejects_even_valid_report(self):
        self.make_report(complete=True)
        for kwargs in ({"source": "c" * 40}, {"digest": "d" * 64}, {"digest": ""}):
            with self.subTest(kwargs=kwargs):
                result = self.run_cli("--report", str(self.report), **kwargs)
                self.assertEqual(result.returncode, 2)
                self.assertEqual(result.stdout, "")

    def test_repacked_zip_with_changed_apk_rejects_old_report(self):
        self.make_report(complete=True)
        # The same observation workflow must bind a privately re-signed APK
        # to its own bytes, not the original CI APK. SDK tools here are fixtures.
        root = Path(self.folder.name)
        signed = b"locally signed synthetic fixture"
        local = root / "local"
        local.mkdir()
        candidate = local / "Al-Tamam-Cloud-Pilot-local-signed.apk"
        candidate.write_bytes(signed)
        original_signer, local_signer = "b" * 64, "c" * 64
        record = {"schema": 1, "package": "com.altamam.app.cloudpilot",
                  "source_commit": SOURCE, "original_archive_sha256": self.digest,
                  "original_apk_sha256": sha(self.apk), "original_signer_sha256": original_signer,
                  "signed_apk_sha256": sha(signed), "pilot_signer_sha256": local_signer,
                  "scope": "private_local_pilot_only", "field_approved": False,
                  "physical_upgrade_verified": False}
        (local / "LOCAL_PILOT_SIGNING.json").write_text(json.dumps(record), encoding="utf-8")
        sdk = root / "sdk"
        tools = sdk / "build-tools/36.0.0"
        tools.mkdir(parents=True)
        signer = tools / "apksigner"
        signer.write_text("#!" + sys.executable + "\n"
            + "import sys\nfrom pathlib import Path\n"
            + "assert sys.argv[1:3] == ['verify', '--print-certs']\n"
            + "data = Path(sys.argv[3]).read_bytes()\n"
            + "pins = " + repr({self.apk: original_signer, signed: local_signer}) + "\n"
            + "print('Signer #1 certificate SHA-256 digest: ' + pins[data])\n", encoding="utf-8")
        signer.chmod(0o700)
        aapt = tools / "aapt2"
        badging = ("package: name='com.altamam.app.cloudpilot' versionCode='1'\n"
                   "uses-permission: name='android.permission.INTERNET'\n"
                   "uses-permission: name='android.permission.ACCESS_NETWORK_STATE'\n"
                   "launchable-activity: name='com.altamam.app.pilot.CloudPilotActivity'\n")
        aapt.write_text("#!" + sys.executable + "\n"
            + "import sys\nfrom pathlib import Path\n"
            + "assert sys.argv[1:3] == ['dump', 'badging']\n"
            + "assert Path(sys.argv[3]).read_bytes() == " + repr(signed) + "\n"
            + "print(" + repr(badging) + ")\n", encoding="utf-8")
        aapt.chmod(0o700)
        args = ("--local-delivery", str(local), "--expected-original-signer-sha256", original_signer,
                "--expected-local-signer-sha256", local_signer, "--expected-local-apk-sha256",
                sha(signed), "--android-sdk", str(sdk))
        local_result = self.run_cli(*args, "--template")
        self.assertEqual(local_result.returncode, 0, local_result.stderr)
        checklist = json.loads(local_result.stdout)
        self.assertEqual(checklist["apk_sha256"], sha(signed))
        self.assertEqual(self.run_cli(*args, "--report", str(self.report)).returncode, 2)
        for cases in checklist["roles"].values():
            for case in cases:
                cases[case] = "pass"
        local_report = root / "local-report.json"
        local_report.write_text(json.dumps(checklist), encoding="utf-8")
        reviewed = self.run_cli(*args, "--report", str(local_report))
        self.assertEqual(reviewed.returncode, 0, reviewed.stderr)
        self.assertFalse(json.loads(reviewed.stdout)["field_approved"])
        candidate.write_bytes(signed + b"tampered")
        self.assertEqual(self.run_cli(*args, "--template").returncode, 2)
        self.apk += b"different bytes"
        self.write_archive()
        result = self.run_cli("--report", str(self.report))
        self.assertEqual(result.returncode, 2)
        self.assertEqual(result.stdout, "")

    def test_bad_manifest_extra_files_and_malformed_report_fail_closed(self):
        for options in ({"extra": True}, {"bad_manifest": True}):
            self.write_archive(**options)
            result = self.run_cli("--template")
            self.assertEqual(result.returncode, 2)
            self.assertEqual(result.stdout, "")
            self.assertNotIn("SECRET_VALUE", result.stderr)
        self.write_archive()
        self.report.write_text('{"password":"SECRET_VALUE"}', encoding="utf-8")
        result = self.run_cli("--report", str(self.report))
        self.assertEqual(result.returncode, 2)
        self.assertNotIn("SECRET_VALUE", result.stdout + result.stderr)

    def test_independent_archive_digest_is_mandatory(self):
        result = subprocess.run(
            [sys.executable, str(SCRIPT), str(self.archive), "--expected-source", SOURCE, "--template"],
            capture_output=True, text=True, timeout=15, check=False)
        self.assertEqual(result.returncode, 2)
        self.assertEqual(result.stdout, "")


if __name__ == "__main__":
    unittest.main()
