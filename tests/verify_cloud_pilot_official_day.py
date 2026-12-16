from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[1]
ACTIVITY = ROOT / "app/src/cloudPilot/java/com/altamam/app/pilot/CloudPilotActivity.kt"


class CloudPilotOfficialDayContract(unittest.TestCase):
    def setUp(self):
        self.src = ACTIVITY.read_text(encoding="utf-8")
        self.invalidate = self.src.split("private fun invalidateDailyEvidenceIfNeeded()", 1)[1].split(
            "private fun scheduleSessionExpiry()", 1)[0]

    def test_previous_day_never_satisfies_current_daily_acceptance(self):
        self.assertIn("val accepted = dailyAcceptedDay ?: return", self.invalidate)
        self.assertIn('if (accepted == java.time.LocalDate.now(java.time.ZoneId.of("Asia/Aden"))) return', self.invalidate)
        for marker in ("dailyAcceptedDay = null", "passed.remove(Step.DAILY)",
                       "passed.remove(Step.LOGOUT)", "clearEditReview()",
                       'rosterRows.text = ""', "renderChecklist()"):
            self.assertIn(marker, self.invalidate)
        for step in ("LOGIN", "REFRESH", "REVALIDATE", "SCOPE", "ROSTER"):
            self.assertNotIn("passed.remove(Step." + step + ")", self.invalidate)
        for marker in ("passed.clear()", "adapter?.clear()", ".logout(", ".refresh(", "submit("):
            self.assertNotIn(marker, self.invalidate)

    def test_day_evidence_is_bound_to_accepted_response_and_reset(self):
        reset = self.src.split("private fun resetChecklist(", 1)[1].split("private fun markStep(", 1)[0]
        self.assertIn("dailyAcceptedDay = null", reset)
        mark = self.src.split("private fun markStep(", 1)[1].split("private fun renderChecklist()", 1)[0]
        self.assertIn("if (Step.DAILY !in passed) dailyAcceptedDay = null", mark)
        daily = self.src.split("is CloudAuthAdapter.Result.DailyBoardObserved -> {", 1)[1].split(
            "CloudAuthAdapter.Result.RemoteLogoutAccepted -> {", 1)[0]
        self.assertLess(daily.index('result.day == java.time.LocalDate.now(java.time.ZoneId.of("Asia/Aden"))'),
                        daily.index("dailyAcceptedDay = result.day"))
        self.assertLess(daily.index("dailyAcceptedDay = result.day"), daily.index("markStep(step)"))
        self.assertEqual(self.src.count("dailyAcceptedDay = result.day"), 1)
        # Preserve the same test count: daily acceptance must also observe
        # the reviewed synthetic fixture, not just a successful empty read.
        fixture = daily.split("val fixtureMatches =", 1)[1].split("if (fixtureMatches)", 1)[0]
        for marker in ("present != null", "absent != null", "result.statuses.size == 2",
                       "result.attendance.size == expectedRows.size", "recorded.keys == expectedRows",
                       "it.revision == 1L", "recorded[ALLOWED_EMPLOYEE_ID]?.statusId == present.id",
                       "recorded[RESTRICTED_EMPLOYEE_ID]?.statusId == absent.id"):
            self.assertIn(marker, fixture)
        self.assertLess(daily.index("if (fixtureMatches)"), daily.index("dailyAcceptedDay = result.day"))
        incomplete = daily.split("showEditReview(result)", 1)[1].split("} else {", 2)[1]
        for marker in ("dailyAcceptedDay = null", "passed.remove(Step.DAILY)",
                       "passed.remove(Step.LOGOUT)", "clearEditReview()", "renderChecklist()"):
            self.assertIn(marker, incomplete)
        self.assertNotIn("markStep(", incomplete)
        self.assertNotIn("discard(current)", incomplete)

    def test_timer_selection_and_operation_boundaries_recheck_day(self):
        for start, end, later in (
            ("private fun scheduleSessionExpiry()", "private fun canOperate(", "sessionHandler.postDelayed"),
            ("private fun renderEditReview()", "private fun updateButtons()", "val board = editBoard"),
            ("private fun operate(", "private fun submit(", "submit(current"),
            ("private fun submit(", "private fun discard(", "when (result)"),
        ):
            block = self.src.split(start, 1)[1].split(end, 1)[0]
            self.assertLess(block.index("invalidateDailyEvidenceIfNeeded()"), block.index(later))
        self.assertNotIn("editSave.isEnabled = true", self.src)


if __name__ == "__main__":
    unittest.main()
