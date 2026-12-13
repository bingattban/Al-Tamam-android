"""Regression checks for independent delivery evidence and upgrade trust."""
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

from check_field_delivery_upgrade import read_identity, verify_delivery, verify_upgrade
from field_apk_delivery_identity import IDENTITY_NAME

CERT = "a" * 64
SOURCE = "b" * 40
DIGEST = "c" * 64


def evidence(version, run):
    return {
        "schema": 1, "package": "com.altamam.app.acceptance",
        "version_code": version, "version_name": f"1.0-field.{version}",
        "apk_sha256": DIGEST, "observed_signer_sha256": CERT,
        "source_commit": SOURCE, "workflow_run_id": str(run),
        "workflow_run_attempt": "1", "signer_trust": "not_established",
    }


def expected(version, run):
    return SOURCE, str(run), "1", str(version), DIGEST


class TrustedFieldDeliveryUpgrade(unittest.TestCase):
    def test_independent_digest_and_signer_pin(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            actual = evidence(426, 100)
            path = root / IDENTITY_NAME
            path.write_text(json.dumps(actual))
            with patch("check_field_delivery_upgrade.describe", return_value=actual):
                self.assertEqual(verify_delivery(root, root, expected(426, 100), CERT.upper()), actual)
                with self.assertRaises(ValueError):
                    verify_delivery(root, root, (*expected(426, 100)[:4], "d" * 64), CERT)
                with self.assertRaises(ValueError):
                    verify_delivery(root, root, expected(426, 100), "e" * 64)
                for changed in (dict(actual, schema=True), dict(actual, signer_trust="trusted"),
                                dict(actual, source_commit="d" * 40),
                                dict(actual, workflow_run_attempt="2"),
                                dict(actual, version_code=425), dict(actual, extra="unexpected")):
                    path.write_text(json.dumps(changed))
                    with self.subTest(changed=changed), self.assertRaises(ValueError):
                        verify_delivery(root, root, expected(426, 100), CERT)

    def test_reject_ambiguous_or_oversized_identity(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            path = root / IDENTITY_NAME
            for invalid in ('{"schema":1,"schema":1}', '[]', 'null', ' ' * 8193, '{'):
                path.write_text(invalid)
                with self.subTest(invalid=invalid[:40]), self.assertRaises(ValueError):
                    read_identity(root)
            path.unlink()
            target = root / "other"
            target.write_text("{}")
            path.symlink_to(target)
            with self.assertRaises(ValueError):
                read_identity(root)

    def test_upgrade_requires_distinct_newer_run_and_version(self):
        old = evidence(426, 100)
        with patch("check_field_delivery_upgrade.verify_delivery",
                   side_effect=[old, evidence(428, 101)]):
            self.assertEqual(verify_upgrade(Path("old"), Path("new"), Path("/tools"),
                                           expected(426, 100), expected(428, 101), CERT),
                             (426, 428))
        for new in (evidence(426, 101), evidence(425, 101),
                    evidence(428, 100), evidence(428, 99)):
            with patch("check_field_delivery_upgrade.verify_delivery", side_effect=[old, new]):
                with self.subTest(new=new), self.assertRaises(ValueError):
                    verify_upgrade(Path("old"), Path("new"), Path("/tools"),
                                   expected(426, 100), expected(428, 101), CERT)


if __name__ == "__main__":
    unittest.main()
