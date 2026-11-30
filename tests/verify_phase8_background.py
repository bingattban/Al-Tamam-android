import unittest
from pathlib import Path

UI = Path(__file__).resolve().parents[1] / "app/src/main/java/com/altamam/app/ui"

def body(file, method):
    return (UI / file).read_text().split(method, 1)[1].split("\n    }", 1)[0]

class BackgroundReadLifecycle(unittest.TestCase):
    def test_popup_pause_cancels_only_its_waiting_read(self):
        stop = body("BaseAuthActivity.kt", "private fun stopReminderPopups()")
        self.assertIn('cancelAuthorizedRead("reminder-popup")', stop)
        self.assertLess(stop.index("reminderGeneration++"), stop.index("cancelAuthorizedRead"))
        self.assertIn("stopReminderPopups()", body("BaseAuthActivity.kt", "override fun onPause()"))
        self.assertIn('worker.cancelLatest(key)', (UI / "BaseAuthActivity.kt").read_text())

    def test_smart_notification_pause_drops_pending_reads(self):
        refresh = body("MainActivity.kt", "private fun refreshNotificationCounterAsync()")
        self.assertIn('latestKey = "smart-notifications"', refresh)
        pause = body("MainActivity.kt", "override fun onPause()")
        self.assertLess(pause.index("notificationsModel.pause()"), pause.index('cancelAuthorizedRead("smart-notifications")'))
        self.assertIn("removeCallbacks(notificationRefresh)", pause)

    def test_home_and_monthly_release_data_on_stop_and_reload(self):
        for file, resume in [("HomeFragment.kt", "renderHome()"), ("MonthlyRosterFragment.kt", "model.refresh(resetPage = false)")]:
            self.assertIn("model.clearView()", body(file, "override fun onStop()"))
            self.assertIn(resume, (UI / file).read_text().split("override fun onResume()", 1)[1].split("\n", 1)[0])
        monthly = body("MonthlyRosterFragment.kt", "override fun onStop()")
        self.assertNotIn("exportTask", monthly) # document picker may stop the Fragment; do not cancel export

    def test_writes_not_keyed(self):
        base = (UI / "BaseAuthActivity.kt").read_text()
        self.assertIn('runAuthorizedTask({ repo.acknowledgeReminderPopup(note.id, note.reminderShownCount) })', base)
        self.assertIn('if (latestKey == null) worker.submit(action)', base)
