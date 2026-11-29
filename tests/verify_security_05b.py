import unittest
from pathlib import Path
ROOT = Path(__file__).resolve().parents[1]
SRC = ROOT / 'app/src/main/java/com/altamam/app'
REPO = (SRC/'data/AlTamamRepository.kt').read_text()
GUARD = (SRC/'security/CredentialAttemptGuard.kt').read_text()
SEC = (SRC/'security/SecurityUtils.kt').read_text()

class CredentialHardening(unittest.TestCase):
    def test_all_account_password_checks_share_budget(self):
        self.assertEqual(REPO.count('credentialAttempts.verify('), 3)
        self.assertNotIn('SecurityUtils.verifyPassword(', REPO)
        self.assertIn('verifyRestoreOperatorPassword(operatorPassword)', REPO.split('override fun deleteAuditLog',1)[1])
    def test_unknown_account_uses_dummy_and_never_authorizes(self):
        self.assertIn('storedHash ?: SecurityUtils.DUMMY_PASSWORD_HASH', GUARD)
        self.assertIn('storedHash != null && verified && eligible', GUARD)
    def test_persistence_and_monotonic_clock(self):
        self.assertIn('credential_attempts_v1', GUARD)
        self.assertIn('@Synchronized', GUARD)
        self.assertIn('.commit()', GUARD)
        self.assertIn('SystemClock::elapsedRealtime', GUARD)
    def test_reservation_precedes_digest(self):
        verify = GUARD.split('fun verify(', 1)[1]
        self.assertLess(verify.index('failures = (failures + 1)'), verify.index('persist()'))
        self.assertLess(verify.index('persist()'), verify.index('verifyDigest('))
        self.assertIn('failures = reservedFailures', verify)
    def test_upgrade_transaction_and_session_version(self):
        login = REPO.split('override fun login(',1)[1].split('override fun saveAuthorizedSettings',1)[0]
        tokens = ['credentialAttempts.verify(', 'SecurityUtils.needsPasswordUpgrade(', 'beginAuditedTransaction(writableDb)', 'currentHash != passwordHash', 'put("password_hash", upgradedHash)', 'sessionUser = getUserByIdInternal', 'writableDb.setTransactionSuccessful()', 'endAuditedTransaction(writableDb)', 'sessionManager.startSession(sessionUser, loginEpoch)']
        self.assertEqual(sorted(login.index(t) for t in tokens), [login.index(t) for t in tokens])
    def test_kdf_policy_and_cleanup(self):
        self.assertIn('PBKDF2_ITERATIONS = 210000', SEC)
        self.assertIn('password.length < 6', SEC)
        self.assertIn('password.fill(', SEC)
        self.assertIn('actual.fill(0)', SEC)
        self.assertIn('iterations !in 10_000..1_000_000', SEC)

if __name__ == '__main__': unittest.main()
