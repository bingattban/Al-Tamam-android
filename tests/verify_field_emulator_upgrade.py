"""Negative and orchestration checks for the isolated in-place upgrade."""
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

from field_emulator_upgrade import check_probe, install, upgrade

ROOT = Path(__file__).resolve().parents[1]
CERT = "a" * 64


class FieldEmulatorUpgrade(unittest.TestCase):
    def test_requires_exact_instrumentation_success(self):
        good = "PASS_RESTART: prepare\nINSTRUMENTATION_CODE: -1\n"
        check_probe(good, "prepare")
        for bad in ("", good.replace("-1", "0"), good + "FAIL: fixture\n",
                    good + "INSTRUMENTATION_CODE: 0\n", good + "PASS_RESTART: prepare\n",
                    good.replace("prepare", "verify"), good + "INSTRUMENTATION_ABORTED\n"):
            with self.subTest(bad=bad), self.assertRaises(ValueError):
                check_probe(bad, "prepare")

    def test_install_requires_success_and_only_replace_flag(self):
        with patch("field_emulator_upgrade.adb", return_value="Success\n") as call:
            install(Path("new.apk"), replace=True)
            call.assert_called_once_with("install", "-r", "new.apk", timeout=120)
        with patch("field_emulator_upgrade.adb", return_value="Failure [INSTALL_FAILED_UPDATE_INCOMPATIBLE]\n"):
            with self.assertRaises(ValueError):
                install(Path("new.apk"), replace=True)

    def test_order_and_uid_failure_before_verification(self):
        for final_uid in ("10100", "10101"):
            with tempfile.TemporaryDirectory() as tmp:
                root = Path(tmp)
                old, old_test, new, new_test = [root / name for name in
                                                ("old.apk", "old-test.apk", "new.apk", "new-test.apk")]
                events = []
                def fake_adb(*args, **kwargs):
                    if args[:3] == ("shell", "pm", "list"):
                        return ""
                    if args[:3] == ("shell", "am", "instrument"):
                        phase = args[-2]
                        events.append(phase)
                        return f"PASS_RESTART: {phase}\nINSTRUMENTATION_CODE: -1\n"
                    if args[:3] == ("shell", "am", "force-stop"):
                        events.append("stop")
                        return ""
                    raise AssertionError(args)
                def fake_checked(*args, **kwargs):
                    if "badging" in args:
                        return "package: name='com.altamam.app.acceptance.test'\n"
                    return ""
                with patch("field_emulator_upgrade.require_emulator"), \
                     patch("field_emulator_upgrade.digest", return_value="hash"), \
                     patch("field_emulator_upgrade.inspect", side_effect=[(2, CERT), (3, CERT)]), \
                     patch("field_emulator_upgrade.signer", return_value=CERT), \
                     patch("field_emulator_upgrade.checked", side_effect=fake_checked), \
                     patch("field_emulator_upgrade.adb", side_effect=fake_adb), \
                     patch("field_emulator_upgrade.version", side_effect=[2, 3]), \
                     patch("field_emulator_upgrade.uid", side_effect=["10100", final_uid]), \
                     patch("field_emulator_upgrade.install",
                           side_effect=lambda apk, replace=False: events.append((apk.name, replace))):
                    if final_uid == "10100":
                        upgrade(old, old_test, new, new_test, root, CERT, "hash", "hash", root)
                    else:
                        with self.assertRaises(ValueError):
                            upgrade(old, old_test, new, new_test, root, CERT, "hash", "hash", root)
                expected = [("old.apk", False), ("old-test.apk", False), "prepare", "stop",
                            ("new.apk", True), ("new-test.apk", True)]
                if final_uid == "10100":
                    expected.append("verify")
                self.assertEqual(events, expected)

    def test_no_publish_or_destructive_device_command(self):
        source = (ROOT / "tests/field_emulator_upgrade.py").read_text()
        workflow = (ROOT / ".github/workflows/field-signer-fixture.yml").read_text()
        for marker in ('"uninstall"', '"clear"', '"-d"'):
            self.assertNotIn(marker, source)
        self.assertIn('"ro.kernel.qemu"', source)
        self.assertIn('key.unlink()', (ROOT / "tests/run_field_signer_fixture.py").read_text())
        self.assertIn("tests/field_emulator_upgrade.py", workflow)
        self.assertNotIn("upload-artifact", workflow)


    def test_real_attendance_fixture_is_required_across_both_phases(self):
        root = ROOT / "app/src/androidTest/java/com/altamam/app"
        restart = (root / "RestartKeyChecks.kt").read_text()
        fixture = (root / "RestartAttendanceChecks.kt").read_text()
        for phase in ("prepare", "verify"):
            self.assertEqual(restart.count(f'RestartAttendanceChecks.run(context, "{phase}")'), 1)
        self.assertIn('check(context.packageName == "com.altamam.app.acceptance")', fixture)
        self.assertIn('check(!file.exists() && !marker.exists())', fixture)
        self.assertIn('repo.approveDailyStatus(ids, leave', fixture)
        self.assertIn('shift.id, ids, preview.signature) == 6', fixture)
        for table in ("employees", "employee_code_registry", "employee_history",
                      "employee_membership_periods", "daily_attendance",
                      "leave_permission_grants", "leave_permission_members", "audit_logs"):
            self.assertIn('"' + table + '"', fixture)
        self.assertIn('PRAGMA integrity_check', fixture)
        self.assertIn('PRAGMA foreign_key_check', fixture)
        self.assertEqual(fixture.count("check(snapshot(db) == expected)"), 2)
        self.assertLess(fixture.index("SQLiteDatabase.OPEN_READONLY"),
                        fixture.index("check(context.deleteDatabase(NAME))"))
        self.assertGreater(fixture.index("check(context.deleteDatabase(NAME))"),
                           fixture.rindex("check(snapshot(db) == expected)"))


if __name__ == "__main__":
    unittest.main()
