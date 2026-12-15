import importlib.util
import json
from pathlib import Path
import unittest
from tempfile import TemporaryDirectory
from contextlib import redirect_stdout, redirect_stderr
from io import StringIO

ROOT = Path(__file__).resolve().parents[1]
spec = importlib.util.spec_from_file_location(
    "review_phone", ROOT / "server/review_cloud_pilot_phone_observations.py")
reviewer = importlib.util.module_from_spec(spec)
spec.loader.exec_module(reviewer)
SOURCE = "a" * 40
APK = "b" * 64


class PhoneObservationReview(unittest.TestCase):
    def setUp(self):
        self.report = reviewer.template(SOURCE, APK)

    def review(self):
        return reviewer.review(json.dumps(self.report).encode(), SOURCE, APK)

    def test_template_is_incomplete_for_all_three_roles(self):
        result = self.review()
        self.assertEqual(result["counts"], {"pass": 0, "fail": 0, "not_run": 60})
        self.assertEqual(len(result["incomplete"]), 60)
        self.assertFalse(result["field_approved"])

    def test_every_case_and_role_is_required(self):
        for role in reviewer.ROLES:
            for case in reviewer.CASES:
                with self.subTest(role=role, case=case):
                    original = self.report["roles"][role].pop(case)
                    with self.assertRaises(ValueError):
                        self.review()
                    self.report["roles"][role][case] = original

    def test_complete_operator_report_never_grants_approval(self):
        for observations in self.report["roles"].values():
            for case in observations:
                observations[case] = "pass"
        result = self.review()
        self.assertEqual(result["status"], "operator_report_complete")
        self.assertEqual(result["counts"]["pass"], 60)
        self.assertFalse(result["independent_evidence_verified"])
        self.assertFalse(result["field_approved"])
        self.report["roles"]["supervisor"]["network_loss"] = "fail"
        self.assertEqual(self.review()["status"], "operator_report_incomplete")

    def test_reject_extra_fields_invalid_states_and_wrong_identity(self):
        for key in ("password", "account", "device_serial", "notes"):
            self.report[key] = "private"
            with self.assertRaises(ValueError):
                self.review()
            del self.report[key]
        for state in (True, 1, None, "PASS", "skipped", {"status": "pass"}):
            self.report["roles"]["admin"]["login"] = state
            with self.assertRaises(ValueError):
                self.review()
        self.report = reviewer.template(SOURCE, APK)
        self.report["source_commit"] = "c" * 40
        with self.assertRaises(ValueError):
            self.review()
        self.report = reviewer.template(SOURCE, APK)
        self.report["apk_sha256"] = "d" * 64
        with self.assertRaises(ValueError):
            self.review()

    def test_duplicate_oversize_and_invalid_encoding(self):
        for raw in (b'{"schema":1,"schema":2}', b' ' * (reviewer.MAX_BYTES + 1),
                    b'\xff', b'[]'):
            with self.assertRaises(ValueError):
                reviewer.review(raw, SOURCE, APK)

    def test_cli_exit_codes_and_no_untrusted_output(self):
        common = ["--expected-source", SOURCE, "--expected-apk-sha256", APK]
        with TemporaryDirectory() as folder:
            path = Path(folder) / "report.json"
            path.write_text(json.dumps(self.report), encoding="utf-8")
            with redirect_stdout(StringIO()):
                self.assertEqual(reviewer.main(common + ["--report", str(path)]), 1)
            for observations in self.report["roles"].values():
                for case in observations:
                    observations[case] = "pass"
            path.write_text(json.dumps(self.report), encoding="utf-8")
            with redirect_stdout(StringIO()) as output:
                self.assertEqual(reviewer.main(common + ["--report", str(path)]), 0)
                self.assertFalse(json.loads(output.getvalue())["field_approved"])
            path.write_text('{"password":"PRIVATE_VALUE"}', encoding="utf-8")
            with redirect_stdout(StringIO()) as output, redirect_stderr(StringIO()) as error:
                self.assertEqual(reviewer.main(common + ["--report", str(path)]), 2)
                self.assertNotIn("PRIVATE_VALUE", output.getvalue() + error.getvalue())


if __name__ == "__main__":
    unittest.main()
