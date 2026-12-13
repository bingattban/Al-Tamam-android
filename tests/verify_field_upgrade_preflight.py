"""Independent field upgrade preflight regression tests (no device or key required)."""
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest.mock import patch

from check_field_upgrade_preflight import compare, inspect, signer

CERT = "a" * 64
OTHER = "b" * 64


def signature(cert=CERT):
    return f"Verifies\nNumber of signers: 1\nSigner #1 certificate SHA-256 digest: {cert}\n"


def badging(version=422, package="com.altamam.app.acceptance"):
    return f"package: name='{package}' versionCode='{version}' versionName='1.0-field.{version}'\n"


class FieldUpgradePreflight(unittest.TestCase):
    def test_single_verified_signer(self):
        self.assertEqual(signer(signature(CERT.upper())), CERT)
        for invalid in ("", signature() * 2, signature().replace("signers: 1", "signers: 2"),
                        signature().replace("Signer #1", "Signer #2"),
                        signature("abc"), signature() + signature(OTHER).splitlines()[-1] + "\n"):
            with self.subTest(invalid=invalid), self.assertRaises(ValueError):
                signer(invalid)

    def test_pinned_certificate_and_strictly_newer_version(self):
        self.assertEqual(compare((422, CERT), (423, CERT), CERT.upper()), (422, 423))
        for previous, candidate, trusted in (
            ((422, CERT), (422, CERT), CERT),
            ((422, CERT), (421, CERT), CERT),
            ((422, CERT), (423, OTHER), CERT),
            ((422, OTHER), (423, OTHER), CERT),
            ((422, OTHER), (423, CERT), CERT),
            ((422, CERT), (423, CERT), ""),
            ((1, CERT), (423, CERT), CERT),
            ((422, CERT), (2100000001, CERT), CERT),
        ):
            with self.subTest(previous=previous, candidate=candidate, trusted=trusted), self.assertRaises(ValueError):
                compare(previous, candidate, trusted)

    def test_actual_tool_contract_and_failure_propagation(self):
        with tempfile.TemporaryDirectory() as tmp:
            apk = Path(tmp) / "candidate.apk"
            apk.write_bytes(b"fixture")
            tools = Path(tmp) / "build-tools"
            def completed(text):
                return subprocess.CompletedProcess([], 0, stdout=text, stderr="")
            with patch("check_field_upgrade_preflight.subprocess.run",
                       side_effect=[completed(signature()), completed(badging())]) as run:
                self.assertEqual(inspect(apk, tools), (422, CERT))
                first, second = run.call_args_list
                self.assertEqual(first.args[0], [str(tools / "apksigner"), "verify", "--verbose",
                                                 "--print-certs", str(apk.resolve())])
                self.assertEqual(second.args[0], [str(tools / "aapt"), "dump", "badging", str(apk.resolve())])
                self.assertTrue(first.kwargs["check"])
                self.assertTrue(second.kwargs["check"])
            with patch("check_field_upgrade_preflight.subprocess.run",
                       side_effect=subprocess.CalledProcessError(1, ["apksigner"])):
                with self.assertRaises(subprocess.CalledProcessError):
                    inspect(apk, tools)
            for invalid in (badging(package="com.altamam.app"), badging(1), badging(422) * 2,
                            badging().replace("versionName='1.0-field.422'", "versionName='1.0'")):
                with patch("check_field_upgrade_preflight.subprocess.run",
                           side_effect=[completed(signature()), completed(invalid)]):
                    with self.assertRaises(ValueError):
                        inspect(apk, tools)
            with self.assertRaises(ValueError):
                inspect(Path(tmp) / "missing.apk", tools)


if __name__ == "__main__":
    unittest.main()
