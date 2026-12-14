"""Host-only regression checks; these do not constitute real device acceptance."""
import json
import hashlib
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

from accept_local_field_signed_pair import (require_local, verify_manifest, verify_pair, accept_pair,
    read_policy, verify_sdk, verify_installed, serial_lock, SDK_FILES, MIN_WINDOW_SECONDS)
from build_local_field_signed_pair import FIELD_NAMES, PRODUCTION_NAMES
from field_apk_delivery_identity import digest

ROOT = Path(__file__).resolve().parents[1]
SOURCE = "a" * 40
PIN = "b" * 64
POLICY = {"sdk_sha256": {}, "app_permissions": ["android.permission.RECEIVE_BOOT_COMPLETED"], "test_permissions": []}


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
                self.assertEqual(verify_pair(root, root, 441, PIN, hashes, POLICY), (app, test))
                app.write_bytes(b"tampered")
                with self.assertRaises(ValueError):
                    verify_pair(root, root, 441, PIN, hashes, POLICY)
                app.write_bytes(b"synthetic app")
                with patch("accept_local_field_signed_pair.signer", return_value="e" * 64):
                    with self.assertRaises(ValueError):
                        verify_pair(root, root, 441, PIN, hashes, POLICY)
                with patch("accept_local_field_signed_pair.local_apk_permissions", return_value=False):
                    with self.assertRaises(ValueError):
                        verify_pair(root, root, 441, PIN, hashes, POLICY)

    def test_physical_serial_and_existing_installation_refused(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            directory = root / "input"
            directory.mkdir()
            with patch("accept_local_field_signed_pair.require_local"), \
                 patch("accept_local_field_signed_pair.verify_source"), \
                 patch("accept_local_field_signed_pair.verify_sdk"), \
                 patch("accept_local_field_signed_pair.serial_lock"), \
                 patch("accept_local_field_signed_pair.run") as run:
                with self.assertRaises(ValueError):
                    accept_pair(directory, root, "physical", SOURCE, 441, PIN,
                                ["c" * 64, "d" * 64], root / "evidence", POLICY, "e" * 64)
                run.assert_not_called()
                run.side_effect = ["device\n", "1\n", "1\n", "package:com.altamam.app\n"]
                with self.assertRaises(ValueError):
                    accept_pair(directory, root, "emulator-5554", SOURCE, 441, PIN,
                                ["c" * 64, "d" * 64], root / "evidence", POLICY, "e" * 64)
                self.assertFalse((root / "evidence").exists())

    def test_acceptance_requires_full_device_and_restart_before_record(self):
        source = (ROOT / "tests/accept_local_field_signed_pair.py").read_text()
        for marker in ("accepted(log)", "validate(log) != 16", "run_android_restart_probe.sh",
                       "verify_manifest(output, source, version, pin, hashes)", "verify_source(source)",
                       "verify_installed(adb, hashes, output)", "verify_sdk(sdk, policy"):
            self.assertLess(source.rindex(marker), source.index('with (output / "LOCAL_SIGNED_ACCEPTANCE.json")'))
        for marker in ('"uninstall"', '"clear"', '":app:assembleDebug"'):
            self.assertNotIn(marker, source)
        self.assertIn('"field_release": "not_approved"', source)


    def test_independent_sdk_policy_and_permission_allowlist(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp).resolve()
            pins = {}
            for name in SDK_FILES:
                path = root / name
                path.parent.mkdir(parents=True, exist_ok=True)
                path.write_bytes(name.encode())
                pins[name] = digest(path)
            policy = dict(POLICY, sdk_sha256=pins)
            file = root / "policy.json"
            file.write_text(json.dumps(policy))
            reviewed = digest(file)
            self.assertEqual(read_policy(file, reviewed), policy)
            verify_sdk(root, pins)
            (root / SDK_FILES[0]).write_bytes(b"substituted")
            with self.assertRaises(ValueError):
                verify_sdk(root, pins)
            file.write_text(json.dumps(dict(policy, app_permissions=["unreviewed.permission"])))
            with self.assertRaises(ValueError):
                read_policy(file, reviewed)

    def test_installed_bytes_must_match_both_apks(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            expected = hashlib.sha256(b"exact").hexdigest()
            def adb(*args, **kwargs):
                if args[:3] == ("shell", "pm", "path"):
                    return "package:/data/app/fixture/base.apk\n"
                if args[0] == "pull":
                    Path(args[2]).write_bytes(b"exact")
                    return ""
                raise AssertionError(args)
            verify_installed(adb, [expected, expected], root)
            with self.assertRaises(ValueError):
                verify_installed(adb, [expected, "0" * 64], root)

    def test_lock_and_date_budget(self):
        with serial_lock("emulator-65432"):
            with self.assertRaises(BlockingIOError):
                with serial_lock("emulator-65432"):
                    self.fail("concurrent emulator lock unexpectedly granted")
        self.assertGreaterEqual(MIN_WINDOW_SECONDS, 240 + 600 + 240)
        source = (ROOT / "tests/accept_local_field_signed_pair.py").read_text()
        self.assertIn('adb("shell", "pm", "list", "packages", "-u")', source)
        self.assertEqual(source.count("verify_installed(adb, hashes, output)"), 2)
        self.assertIn("Keep partial evidence; retry", source)
        builder = (ROOT / "tests/build_local_field_signed_pair.py").read_text()
        self.assertIn('"worktree", "add", "--detach", str(build_root), args.source', builder)
        self.assertIn('cwd=build_root, env=env', builder)


if __name__ == "__main__":
    unittest.main()
