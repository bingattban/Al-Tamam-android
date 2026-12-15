from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[1]
ACTIVITY = ROOT / "app/src/cloudPilot/java/com/altamam/app/pilot/CloudPilotActivity.kt"


class CloudPilotStaleDayContract(unittest.TestCase):
    def setUp(self):
        self.src = ACTIVITY.read_text(encoding="utf-8")
        self.daily = self.src.split("is CloudAuthAdapter.Result.DailyBoardObserved -> {", 1)[1].split(
            "CloudAuthAdapter.Result.RemoteLogoutAccepted -> {", 1)[0]
        self.stale = self.daily.split("if (matchesScope && result.day !=", 1)[1].split(
            "else if (matchesScope && result.day ==", 1)[0]

    def test_stale_branch_requires_exact_authorized_scope(self):
        scope = self.daily.split("val matchesScope =", 1)[1].split("if (matchesScope", 1)[0]
        for marker in ("result.organizationId == ORGANIZATION_ID", "result.role == expectedRole",
                       "step == Step.DAILY", "result.employees.map { it.id }.toSet() == expected",
                       "result.employees.size == expected.size"):
            self.assertIn(marker, scope)
        self.assertIn('java.time.LocalDate.now(java.time.ZoneId.of("Asia/Aden"))', self.stale)
        self.assertIn("discard(current)", self.daily.split("else if (matchesScope", 1)[1])

    def test_stale_response_removes_evidence_without_automatic_retry(self):
        for marker in ("dailyAcceptedDay = null", "passed.remove(Step.DAILY)",
                       "passed.remove(Step.LOGOUT)", "clearEditReview()", 'rosterRows.text = ""',
                       "renderChecklist()"):
            self.assertIn(marker, self.stale)
        for marker in ("discard(current)", "resetChecklist()", "markStep(", "showEditReview(",
                       "submit(", "operate(", ".refresh(", ".logout(", "worker.execute"):
            self.assertNotIn(marker, self.stale)
        self.assertIn("Step.DAILY -> Step.ROSTER in passed", self.src)
        self.assertIn("daily.isEnabled = active && canOperate(Step.DAILY)", self.src)

    def test_generation_network_and_expiry_fences_precede_daily_handling(self):
        submit = self.src.split("private fun submit(", 1)[1].split("private fun discard(", 1)[0]
        for marker in ("if (ticket != generation", "!ensureSessionCurrent()",
                       "invalidateDailyEvidenceIfNeeded()"):
            self.assertLess(submit.index(marker), submit.index("when (result)"))
        self.assertLess(self.daily.index("else if (matchesScope && result.day =="),
                        self.daily.index("dailyAcceptedDay = result.day"))
        self.assertNotIn("editSave.isEnabled = true", self.src)


if __name__ == "__main__":
    unittest.main()
