"""Wiring checks; behavioral cases live in verify_session_06c.kt."""
import unittest
from pathlib import Path
P = Path(__file__).resolve().parents[1] / 'app/src/main/java/com/altamam/app'
R = (P/'data/AlTamamRepository.kt').read_text()
S = (P/'security/SecurityUtils.kt').read_text()
class Session06C(unittest.TestCase):
    def test_login_captures_epoch_before_auth_and_publishes_after_commit(self):
        login = R.split('override fun login(',1)[1].split('override fun saveAuthorizedSettings',1)[0]
        tokens = ['sessionManager.captureLoginEpoch()', 'credentialAttempts.verify(', 'endAuditedTransaction(writableDb)', 'sessionManager.startSession(sessionUser, loginEpoch)']
        self.assertEqual([login.index(t) for t in tokens], sorted(login.index(t) for t in tokens))
    def test_logout_and_restore_invalidate_pending_session(self):
        logout = R.split('override fun logout()',1)[1].split('override fun requireActiveSession()',1)[0]
        self.assertLess(logout.index('sessionManager.authorizedBinding()'), logout.index('sessionManager.currentUser'))
        self.assertIn('sessionManager.clearIfBinding(binding)', logout)
        self.assertIn('sessionManager.cancelPendingLoginIfNoSession()', logout)
        self.assertIn('sessionManager.clearSession() // Restored users', R)
        self.assertIn('loginEpoch = Any()', S.split('fun clearSession()',1)[1].split('fun getSettings()',1)[0])
    def test_uuid_session_never_uses_legacy_clock_fallback(self):
        body = S.split('fun millisUntilTimeout()',1)[1].split('fun isTimedOut()',1)[0]
        self.assertLess(body.index('if (elapsed <= 0L) return 0L'), body.index('SessionTimeoutPolicy.remainingMillis('))
if __name__ == '__main__': unittest.main()
