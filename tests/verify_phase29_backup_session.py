"""Source regression guards; actual Android backup execution remains a device gate."""
from pathlib import Path
import unittest
R=(Path(__file__).resolve().parents[1]/"app/src/main/java/com/altamam/app/data/AlTamamRepository.kt").read_text()
class BackupSession(unittest.TestCase):
    def section(self, name, end):
        return R.split(name,1)[1].split(end,1)[0]
    def test_status_rechecks_same_session_after_file_listing(self):
        s=self.section("override fun dailyBackupStatus()", "override fun readDailyBackup(")
        self.assertEqual(s.count("requireRole(UserRole.SUPER_ADMIN)"),2)
        self.assertLess(s.index("dailyBackups.copies()"),s.index("val current = requireRole"))
        self.assertLess(s.index("current.sessionOwnerId != actor.sessionOwnerId"),s.index("return result"))
        self.assertIn("current.authVersion != actor.authVersion",s)
    def test_rejected_backup_reads_clear_buffers(self):
        for start,end in [("override fun readDailyBackup(","private fun reconcileDailyPublications"),("override fun readPreRestoreSafetyBackup(","private fun replaceBackupPayload")]:
            s=self.section(start,end)
            self.assertLess(s.index("BackupByteLimits.readFile"),s.index("val current = requireRole"))
            self.assertIn("current.authVersion != actor.authVersion",s)
            self.assertIn("bytes.fill(0)",s)
            self.assertLess(s.index("bytes.fill(0)"),s.index("throw failure"))
    def test_manual_backup_checks_after_audit_and_before_return(self):
        s=self.section("override fun createEncryptedBackup(","private fun safetyBackupFile(")
        tokens=["val encrypted = encodeBackup", "authenticatedWrite(writeDb, actor)", "insertAuditLog(writeDb", "verifyTransactionActor(writeDb, actor)", "val current = requireRole", "return encrypted", "encrypted.fill(0)", "throw failure"]
        self.assertEqual([s.index(t) for t in tokens],sorted(s.index(t) for t in tokens))
        self.assertIn("current.sessionOwnerId != actor.sessionOwnerId",s)
        self.assertIn("current.authVersion != actor.authVersion",s)
