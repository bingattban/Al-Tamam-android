from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[1]
ACTIVITY = ROOT / "app/src/cloudPilot/java/com/altamam/app/pilot/CloudPilotActivity.kt"


class CloudPilotCancelContract(unittest.TestCase):
    def setUp(self):
        self.source = ACTIVITY.read_text(encoding="utf-8")
        self.cancel = self.source.split("private fun cancelInFlight()", 1)[1].split(
            "private fun expireSession()", 1)[0]

    def test_cancel_invalidates_ticket_and_clears_local_state(self):
        for marker in ("if (!foreground || !busy || adapter == null) return",
                       "cancelSessionExpiry()", "generation++", "adapter?.clear()",
                       "adapter = null", "expectedRole = null", "password.text.clear()",
                       "resetChecklist()", "updateButtons()"):
            self.assertIn(marker, self.cancel)
        self.assertLess(self.cancel.index("generation++"), self.cancel.index("adapter?.clear()"))
        self.assertLess(self.cancel.index("adapter?.clear()"), self.cancel.index("adapter = null"))
        self.assertLess(self.cancel.index("resetChecklist()"), self.cancel.index("updateButtons()"))
        reset = self.source.split("private fun resetChecklist(", 1)[1].split(
            "private fun markStep(", 1)[0]
        for marker in ("passed.clear()", 'rosterRows.text = ""', "clearEditReview()"):
            self.assertIn(marker, reset)

    def test_worker_drains_before_another_operation(self):
        self.assertIn("::cancelInFlight", self.source)
        self.assertIn("cancelRequest.isEnabled = foreground && busy && adapter != null", self.source)
        self.assertIn("login.isEnabled = foreground && networkReady && !busy && adapter == null", self.source)
        for forbidden in ("busy = false", "worker.", ".logout(", ".refresh(", "submit(", "signIn("):
            self.assertNotIn(forbidden, self.cancel)
        submit = self.source.split("private fun submit(", 1)[1].split(
            "private fun discard(", 1)[0]
        self.assertLess(submit.index("busy = true"), submit.index("worker.execute"))
        self.assertLess(submit.index("runOnUiThread"), submit.index("busy = false"))
        stale = submit.split("if (ticket != generation", 1)[1].split(
            "if (result !is", 1)[0]
        self.assertIn("adapter !== current", stale)
        self.assertIn("current.clear()", stale)
        self.assertIn("return@runOnUiThread", stale)
        self.assertLess(submit.index("if (ticket != generation"), submit.index("when (result)"))

    def test_cancel_never_claims_remote_revocation_or_enables_writes(self):
        self.assertIn("لم يُؤكد إلغاء الجلسة على السيرفر", self.cancel)
        self.assertNotIn("RemoteLogoutAccepted", self.cancel)
        self.assertNotIn("editSave.isEnabled = true", self.source)
        self.assertNotIn("prepareAttendanceEdit(", self.source)
        self.assertNotIn("prepareReviewedEdit(", self.source)


if __name__ == "__main__":
    unittest.main()
