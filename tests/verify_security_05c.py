import unittest
from pathlib import Path
P=Path(__file__).resolve().parents[1]/'app/src/main/java/com/altamam/app'
def src(name): return (P/name).read_text()
class SessionIdentity(unittest.TestCase):
    def test_binding_rotates_and_old_cache_cannot_overwrite(self):
        s=src('security/SecurityUtils.kt')
        for t in ('UUID.randomUUID().toString()', '.putString(KEY_SESSION_ID, bound.sessionId)', 'binding() != expected', 'user.authVersion != expected.authVersion', 'user.sessionId.isNotBlank()', 'Binding(user.id, user.authVersion, user.sessionId)', '&& !isTimedOut()', '.remove(KEY_SESSION_ID)'):
            self.assertIn(t,s)
    def test_transaction_guard_still_checks_account_and_exact_session(self):
        r=src('data/AlTamamRepository.kt')
        block=r.split('private fun verifyTransactionActor(',1)[1].split('private inline fun',1)[0]
        self.assertIn('sessionManager.matches(actor)',block)
        self.assertIn('isTransactionActorAuthorized(db, actor)',block)
        self.assertIn('sessionManager.clearIfOwner(actor.sessionOwnerId to actor.authVersion)',block)
    def test_queue_and_file_workers_are_scoped(self):
        self.assertIn('withOwner(expected.sessionOwnerId to expected.authVersion)',src('ui/BaseAuthActivity.kt'))
        b=src('ui/BackupActivity.kt'); self.assertIn('sessionManager.withOwner(owner, block)',b); self.assertEqual(b.count('fileTasks.submit {'), b.count('ownedResult(owner) {'))
        self.assertIn('sessionManager.withOwner(snapshot.userId to snapshot.authVersion)',src('ui/MonthlyRosterFragment.kt'))
    def test_preview_signatures_include_session(self):
        r=src('data/AlTamamRepository.kt')
        for t in ('listOf("daily-approval-v3", officialDate.toString(), actor.id, actor.sessionId, actor.authVersion.toString()', 'parsed.warnings, checked, actor.sessionId', 'preview.previewSessionId != actor.sessionId'):
            self.assertIn(t,r)
        self.assertIn('fingerprint.add("correction-v2", actor.id, actor.authVersion.toString(), actor.sessionId',src('data/local/AttendanceCorrectionPlanner.kt'))
        self.assertIn('it.previewOwnerKey == request.owner.first',src('ui/state/ExcelImportViewModel.kt'))
    def test_old_activity_does_not_clear_replacement_login(self):
        b=src('ui/BaseAuthActivity.kt').split('protected fun redirectToLogin(',1)[1]
        self.assertIn('live.owner != owner',b)
        self.assertLess(b.index('live.owner != owner'),b.index('clearIfOwner(owner)'))
        self.assertNotIn('clearSession()',b)
    def test_notifications_and_settings_bound_to_actor(self):
        s=src('security/SecurityUtils.kt')
        for t in ('fun saveSettingsFor(actor: UserAccount', 'fun markNotificationRead(notifId: String, actor: UserAccount)', 'fun getReadNotificationIds(actor: UserAccount)'):
            self.assertIn(t,s); self.assertIn('matches(actor)',s.split(t,1)[1].split('\n    }',1)[0])
