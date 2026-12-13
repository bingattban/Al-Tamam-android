"""Host-only regression checks; these do not constitute real device acceptance."""
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

from accept_local_field_signed_pair import require_local, verify_manifest, verify_pair, accept_pair
from build_local_field_signed_pair import FIELD_NAMES, PRODUCTION_NAMES
from field_apk_delivery_identity import digest

ROOT = Path(__file__).resolve().parents[1]
SOURCE = "a" * 40
PIN = "b" * 64


class LocalSignedAcceptance(unittest.TestCase):
    def test_local_secret_free_context(self):
        require_local({})
        for name in ("CI", "GITHUB_ACTIONS", "ALTAMAM_FIELD_SIGNING", "ALTAMAM_FIELD_FIXTURE",
                     *FIELD_NAMES, *PRODUCTION_NAMES):
            with self.subTest(name=name), self.assertRaises(ValueError):
                require_local({name: "unexpected"})

    def test_exact_manifest_rejects_wrong_source_version_hash_or_duplicates(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            hashes = ["c" * 64, "d" * 64]
            record = {"schema": 1, "source_commit": SOURCE, "version_code": 441,
                      "certificate_sha256": PIN, "app_sha256": hashes[0], "test_sha256": hashes[1],
                      "scope": "local_signed_unaccepted"}
            path = root / "LOCAL_SIGNED_PAIR.json"
            def write(value):
                path.write_text(json.dumps(value, sort_keys=True, indent=2) + "\n")
            write(record)
            verify_manifest(root, SOURCE, 441, PIN, hashes)
            for key, wrong in (("source_commit", "f" * 40), ("version_code", 440),
                               ("certificate_sha256", "e" * 64), ("app_sha256", "e" * 64),
                               ("scope", "approved"), ("schema", True)):
                write(dict(record, **{key: wrong}))
                with self.subTest(key=key), self.assertRaises(ValueError):
                    verify_manifest(root, SOURCE, 441, PIN, hashes)
            write(record)
            path.write_text(path.read_text().replace('"schema": 1,', '"schema": 1, "schema": 1,'))
            with self.assertRaises(ValueError):
                verify_manifest(root, SOURCE, 441, PIN, hashes)

    def test_pair_signature_permission_and_digest_gate(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            app, test = root / "app.apk", root / "test.apk"
            app.write_bytes(b"synthetic app")
            test.write_bytes(b"synthetic test")
            hashes = [digest(app), digest(test)]
            def report(*args):
                if "badging" in args:
                    return "package: name='com.altamam.app.acceptance.test'\n"
                if "permissions" in args:
                    if args[-1].endswith("test.apk"):
                        return "package: com.altamam.app.acceptance.test\n"
                    return ("package: com.altamam.app.acceptance\n"
                            "uses-permission: name='android.permission.RECEIVE_BOOT_COMPLETED'\n")
                return "signature"
            with patch("accept_local_field_signed_pair.inspect", return_value=(441, PIN)), \
                 patch("accept_local_field_signed_pair.signer", return_value=PIN), \
                 patch("accept_local_field_signed_pair.run", side_effect=report):
                self.assertEqual(verify_pair(root, root, 441, PIN, hashes), (app, test))
                app.write_bytes(b"tampered")
                with self.assertRaises(ValueError):
                    verify_pair(root, root, 441, PIN, hashes)
                app.write_bytes(b"synthetic app")
                with patch("accept_local_field_signed_pair.signer", return_value="e" * 64):
                    with self.assertRaises(ValueError):
                        verify_pair(root, root, 441, PIN, hashes)
                with patch("accept_local_field_signed_pair.local_apk_permissions", return_value=False):
                    with self.assertRaises(ValueError):
                        verify_pair(root, root, 441, PIN, hashes)

    def test_physical_serial_and_existing_installation_refused(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            directory = root / "input"
            directory.mkdir()
            with patch("accept_local_field_signed_pair.require_local"), \
                 patch("accept_local_field_signed_pair.verify_source"), \
                 patch("accept_local_field_signed_pair.run") as run:
                with self.assertRaises(ValueError):
                    accept_pair(directory, root, "physical", SOURCE, 441, PIN,
                                ["c" * 64, "d" * 64], root / "evidence")
                run.assert_not_called()
                run.side_effect = ["device\n", "1\n", "1\n", "package:com.altamam.app\n"]
                with self.assertRaises(ValueError):
                    accept_pair(directory, root, "emulator-5554", SOURCE, 441, PIN,
                                ["c" * 64, "d" * 64], root / "evidence")
                self.assertFalse((root / "evidence").exists())

    def test_acceptance_requires_full_device_and_restart_before_record(self):
        source = (ROOT / "tests/accept_local_field_signed_pair.py").read_text()
        for marker in ("accepted(log)", "validate(log) != 16", "run_android_restart_probe.sh",
                       "verify_manifest(output, source, version, pin, hashes)", "verify_source(source)"):
            self.assertLess(source.rindex(marker), source.index('with (output / "LOCAL_SIGNED_ACCEPTANCE.json")'))
        for marker in ('"uninstall"', '"clear"', '":app:assembleDebug"'):
            self.assertNotIn(marker, source)
        self.assertIn('"field_release": "not_approved"', source)


if __name__ == "__main__":
    unittest.main()
