import importlib.util
from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[1]
spec = importlib.util.spec_from_file_location(
    "pilot_signer", ROOT / "server/cloud_pilot_signer_fingerprint.py")
signer = importlib.util.module_from_spec(spec)
spec.loader.exec_module(signer)
DIGEST = "a" * 64
ROW = "Signer #1 certificate SHA-256 digest: " + DIGEST


class PilotSignerEvidence(unittest.TestCase):
    def test_single_certificate_digest(self):
        self.assertEqual(signer.fingerprint("Signer #1 certificate DN: CN=Android Debug\n" + ROW +
                                           "\nSigner #1 certificate SHA-1 digest: abc\n"), DIGEST)

    def test_missing_malformed_duplicate_or_multiple_signers_rejected(self):
        for report in ("", ROW[:-1], ROW + " extra", ROW.upper(), ROW + "\n" + ROW,
                       ROW + "\n" + ROW.replace("#1", "#2"), ROW.replace("#1", "#2"),
                       "x" * (signer.MAX_REPORT + 1)):
            with self.subTest(report_length=len(report)):
                with self.assertRaises(ValueError):
                    signer.fingerprint(report)

    def test_real_signature_gate_on_delivered_bytes_before_publication(self):
        script = (ROOT / "tests/build_cloud_pilot.sh").read_text(encoding="utf-8")
        copy = 'cp "$normal" "$out/delivery/Al-Tamam-Cloud-Pilot-debug.apk"'
        verify = '"$apksigner" verify --print-certs "$out/delivery/Al-Tamam-Cloud-Pilot-debug.apk"'
        parse = 'python3 server/cloud_pilot_signer_fingerprint.py "$out/pilot-signature.txt"'
        self.assertIn("set -euo pipefail", script)
        self.assertLess(script.index(copy), script.index(verify))
        self.assertLess(script.index(verify), script.index(parse))
        self.assertLess(script.index(parse), script.index("sha256sum Al-Tamam-Cloud-Pilot-debug.apk"))
        self.assertLess(script.index(parse), script.index("printf 'directory="))
        self.assertNotIn("|| true", script[script.index(copy):script.index(parse)])

    def test_signer_verifier_changes_trigger_pilot_workflow(self):
        workflow = (ROOT / ".github/workflows/cloud-pilot-build.yml").read_text(encoding="utf-8")
        self.assertIn("'server/cloud_pilot_signer_fingerprint.py'", workflow)
        self.assertIn("'tests/verify_cloud_pilot_signer_evidence.py'", workflow)


if __name__ == "__main__":
    unittest.main()
