"""Regression checks for exact field delivery identity and fail-closed publication."""
import hashlib
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

from field_apk_delivery_identity import APK_NAME, IDENTITY_NAME, describe, write_identity

SOURCE = "a" * 40
CERT = "b" * 64


class FieldDeliveryIdentity(unittest.TestCase):
    def test_exact_artifact_and_observed_signer(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            apk = root / APK_NAME
            apk.write_bytes(b"accepted APK fixture")
            checksum = hashlib.sha256(apk.read_bytes()).hexdigest()
            (root / "SOURCE_COMMIT.txt").write_text(SOURCE + "\n")
            (root / "SHA256SUMS.txt").write_text(checksum + "  " + APK_NAME + "\n")
            with patch("field_apk_delivery_identity.inspect", return_value=(424, CERT)):
                record = describe(root, root, SOURCE, "123", "1", "424")
                self.assertEqual(record["apk_sha256"], checksum)
                self.assertEqual(record["observed_signer_sha256"], CERT)
                self.assertEqual(record["signer_trust"], "not_established")
                self.assertEqual(record["source_commit"], SOURCE)
                self.assertEqual(record["version_name"], "1.0-field.424")
                write_identity(root, record)
                self.assertEqual(json.loads((root / IDENTITY_NAME).read_text()), record)
                with self.assertRaises(FileExistsError):
                    write_identity(root, record)
                for args in ((SOURCE, "123", "1", "423"), (SOURCE, "0", "1", "424"),
                             ("c" * 40, "123", "1", "424"), (SOURCE, "123", "01", "424")):
                    with self.subTest(args=args), self.assertRaises(ValueError):
                        describe(root, root, *args)
                apk.write_bytes(b"tampered")
                with self.assertRaises(ValueError):
                    describe(root, root, SOURCE, "123", "1", "424")

    def test_rejects_extra_checksum_entry_and_symlink(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            apk = root / APK_NAME
            apk.write_bytes(b"fixture")
            checksum = hashlib.sha256(apk.read_bytes()).hexdigest()
            (root / "SOURCE_COMMIT.txt").write_text(SOURCE + "\n")
            manifest = root / "SHA256SUMS.txt"
            manifest.write_text(checksum + "  " + APK_NAME + "\nextra\n")
            with patch("field_apk_delivery_identity.inspect", return_value=(424, CERT)) as inspect:
                with self.assertRaises(ValueError):
                    describe(root, root, SOURCE, "123", "1", "424")
                inspect.assert_not_called()
                manifest.unlink()
                target = root / "other.txt"
                target.write_text(checksum + "  " + APK_NAME + "\n")
                manifest.symlink_to(target)
                with self.assertRaises(ValueError):
                    describe(root, root, SOURCE, "123", "1", "424")

    def test_publication_order_and_benchmark_exclusion(self):
        root = Path(__file__).resolve().parents[1]
        final = (root / ".github/workflows/android-acceptance.yml").read_text().split("  android-test-apk:\n", 1)[1]
        self.assertLess(final.index("cmp "), final.index("field_apk_delivery_identity.py"))
        self.assertLess(final.index("field_apk_delivery_identity.py"),
                        final.index("Publish test APK only after all gates succeed"))
        self.assertIn("if: ${{ inputs.full_benchmark != true }}", final.replace("\\", ""))


if __name__ == "__main__":
    unittest.main()
