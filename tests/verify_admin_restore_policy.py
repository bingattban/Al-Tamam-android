import unittest
from pathlib import Path
P=Path(__file__).resolve().parents[1]/'app/src/main/java/com/altamam/app'
R=(P/'data/AlTamamRepository.kt').read_text()
U=(P/'ui/BackupActivity.kt').read_text()
def section(a,b): return R.split(a,1)[1].split(b,1)[0]
class AdminRestorePolicy(unittest.TestCase):
    def test_admin_restore_rechecks_actor_and_preserves_accounts(self):
        s=section('override fun restoreEncryptedBackup(', '// INTERNAL HELPERS')
        for token in ('requireRole(UserRole.SUPER_ADMIN, UserRole.ADMIN)', 'verifyRestoreOperatorPassword(operatorPassword)', 'savePreRestoreSafetyBackup(db, actor, safetyPassphrase)', 'if (actor.role == UserRole.ADMIN) preserveLiveAccountsForAdminRestore(db, payload)', 'replaceBackupPayload(db, payload', 'if (actor.role == UserRole.ADMIN) verifyTransactionActor(db, actor)', 'db.setTransactionSuccessful()'):
            self.assertIn(token,s)
        self.assertLess(s.index('preserveLiveAccountsForAdminRestore(db, payload)'),s.index('replaceBackupPayload(db, payload'))
        self.assertLess(s.index('savePreRestoreSafetyBackup(db, actor, safetyPassphrase)'),s.index('preserveLiveAccountsForAdminRestore(db, payload)'))
    def test_current_accounts_and_security_metadata_only(self):
        s=(P/'data/local/BackupPayloadQueries.kt').read_text().split('internal fun preserveLiveAccountsForAdminRestore(',1)[1].split('internal fun encodeBackup(',1)[0]
        for token in ('captureBackupTable(db, "users")', 'captureBackupTable(db, "system_meta")', 'payload.put("users", liveUsers)', 'payload.put("system_meta", safeMeta)', 'linked !in employeeStates', 'employeeStates[linked] != 1', '!= "last_rollover_date"', '== "last_rollover_date"'):
            self.assertIn(token,s)
        self.assertNotIn('payload.getJSONArray("users")',s)
    def test_password_is_current_and_bound_to_role_and_version(self):
        s=section('override fun verifyRestoreOperatorPassword(', 'override fun restoreEncryptedBackup(')
        self.assertIn('role=? AND auth_version=?',s)
        self.assertIn('arrayOf(actor.id, actor.role.dbValue, actor.authVersion.toString())',s)
    def test_full_export_still_root_only(self):
        for a,b in [('override fun createEncryptedBackup(', 'private fun safetyBackupFile('),('override fun readPreRestoreSafetyBackup(', 'private fun replaceBackupPayload(')]:
            self.assertIn('requireRole(UserRole.SUPER_ADMIN)',section(a,b))
        self.assertIn('if (canExportFullBackup) item',U)
        safety = U.split('if (canExportFullBackup) item { TamamCard {\n                    TamamSectionHeader("نسخ الأمان الاحترازية',1)[1].split('} }',1)[0]
        self.assertIn('for (index in 0..2)',safety)
        self.assertIn('exportSafetyBackup(index)',safety)
        self.assertEqual(U.count('exportSafetyBackup(index)'),1)
if __name__=='__main__': unittest.main()
