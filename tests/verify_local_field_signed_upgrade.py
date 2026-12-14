"""Host regression tests only; not an actual field-key upgrade."""
import tempfile
from pathlib import Path
import unittest
from unittest.mock import patch

from accept_local_field_signed_upgrade import check_sources, rehearse, installed_identity
from field_apk_delivery_identity import digest

ROOT = Path(__file__).resolve().parents[1]


class LocalSignedUpgrade(unittest.TestCase):
    def test_source_order_and_review_required(self):
        old, new = "a" * 40, "b" * 40
        with patch("accept_local_field_signed_upgrade.verify_source") as verify, \
             patch("accept_local_field_signed_upgrade.run") as run:
            check_sources(old, new)
            verify.assert_called_once_with(new)
            run.assert_called_once_with("git", "merge-base", "--is-ancestor", old, new)
            for first, second in ((old, old), ("bad", new)):
                with self.assertRaises(ValueError):
                    check_sources(first, second)

    def test_exact_installed_identity(self):
        def adb(*args):
            if args[:2] == ("shell", "dumpsys"):
                return "versionCode=447 minSdk=26\n"
            return "package:com.altamam.app.acceptance uid:10123\n"
        self.assertEqual(installed_identity(adb), (447, "10123"))
        with self.assertRaises(ValueError):
            installed_identity(lambda *args: "versionCode=447\nversionCode=448\n")

    def test_rehearsal_order_and_no_acceptance_on_uid_change(self):
        for final_uid in ("10123", "10124"):
            with tempfile.TemporaryDirectory() as tmp:
                root = Path(tmp)
                pairs = []
                identities = []
                for version in (447, 448):
                    pair = tuple(root / f"{version}-{name}.apk" for name in ("app", "test"))
                    for apk in pair:
                        apk.write_bytes(apk.name.encode())
                    pairs.append(pair)
                    identities.append(("a" * 40 if version == 447 else "b" * 40,
                                       version, *[digest(apk) for apk in pair]))
                events = []
                def adb(*args, **kwargs):
                    if args[0] == "install":
                        events.append(("install", "-r" in args, Path(args[-1]).name))
                        return "Success\n"
                    if args[:3] == ("shell", "am", "instrument"):
                        phase = args[-2]
                        events.append(phase)
                        return f"PASS_RESTART: {phase}\nINSTRUMENTATION_CODE: -1\n"
                    if args[:3] == ("shell", "am", "force-stop"):
                        events.append("stop")
                        return ""
                    raise AssertionError(args)
                with patch("accept_local_field_signed_upgrade.installed_identity",
                           side_effect=[(447, "10123"), (448, final_uid), (448, final_uid)]), \
                     patch("accept_local_field_signed_upgrade.verify_installed") as verified:
                    if final_uid == "10123":
                        rehearse(adb, *pairs, *identities, root)
                        self.assertEqual(verified.call_count, 3)
                    else:
                        with self.assertRaises(ValueError):
                            rehearse(adb, *pairs, *identities, root)
                expected = [("install", False, "447-app.apk"), ("install", False, "447-test.apk"),
                            "prepare", "stop", ("install", True, "448-app.apk"),
                            ("install", True, "448-test.apk")]
                if final_uid == "10123":
                    expected.append("verify")
                self.assertEqual(events, expected)

    def test_preserve_existing_acceptance_and_require_rehearsal(self):
        source = (ROOT / "tests/accept_local_field_signed_upgrade.py").read_text()
        for marker in ('"LOCAL_SIGNED_ACCEPTANCE.json"', "accepted(log)", "validate(log) != 16",
                       'check_probe(log, phase)', "with serial_lock(serial)", "rehearse(adb, copied[0]",
                       'verify_evidence(output / "candidate"', 'check_sources(previous[0], candidate[0])'):
            self.assertLess(source.rindex(marker), source.index('with (output / "LOCAL_SIGNED_UPGRADE.json")'))
        for marker in ('"uninstall"', '"clear"', '":app:assembleDebug"'):
            self.assertNotIn(marker, source)
        self.assertIn('"field_release": "not_approved"', source)


if __name__ == "__main__":
    unittest.main()
