"""Phase 06E source wiring; real Android transactions remain device gates."""
import unittest
from pathlib import Path
P=Path(__file__).resolve().parents[1]/'app/src/main/java/com/altamam/app'
R=(P/'data/AlTamamRepository.kt').read_text()
B=(P/'data/local/BackupPayloadQueries.kt').read_text()
D=(P/'security/DailyBackupStore.kt').read_text()

class Backup06E(unittest.TestCase):
    def test_legacy_defaults_only_for_absent_tables(self):
        s=B.split('internal fun validateBackupTableShape(',1)[1].split('internal fun inspectEncryptedBackup(',1)[0]
        self.assertLess(s.index('if (table !in keys)'),s.index('absent.add(table)'))
        self.assertIn('payload.optJSONArray(table)\n            ?: throw DomainException',s)
        self.assertLess(s.index('if (rows.length() > 250_000)'),s.index('for (table in absent) payload.put'))
    def test_shape_after_hash_validation(self):
        s=B.split('internal fun inspectEncryptedBackup(',1)[1]
        self.assertLess(s.index('constantTimeHexEquals'),s.index('validateBackupTableShape(payload, schemaVersion)'))
        self.assertIn('is Int -> value',s)
        self.assertIn('else -> -1',s)
    def test_safety_readback_before_publish_and_retention(self):
        s=R.split('private fun savePreRestoreSafetyBackup(',1)[1].split('override fun readPreRestoreSafetyBackup(',1)[0]
        self.assertLess(s.index('out.fd.sync()'),s.index('BackupByteLimits.verifyWrittenFile(temporary, encrypted)'))
        self.assertLess(s.index('BackupByteLimits.verifyWrittenFile(temporary, encrypted)'),s.index('Files.move'))
        self.assertLess(s.index('Files.move'),s.index('safetyBackupFiles().drop(3)'))
    def test_daily_and_credential_readback(self):
        s=D.split('private fun atomicWrite(',1)[1]
        self.assertLess(s.index('out.fd.sync()'),s.index('BackupByteLimits.verifyWrittenFile(temp, bytes)'))
        self.assertLess(s.index('BackupByteLimits.verifyWrittenFile(temp, bytes)'),s.index('Files.move'))
    def test_final_restore_session_gate(self):
        s=R.split('override fun restoreEncryptedBackup(',1)[1].split('// INTERNAL HELPERS',1)[0]
        self.assertLess(s.index('insertAuditLog(db, "استعادة نسخة احتياطية"'),s.rindex('if (actor.role == UserRole.ADMIN) verifyTransactionActor(db, actor)'))
        self.assertLess(s.rindex('if (actor.role == UserRole.ADMIN) verifyTransactionActor(db, actor)'),s.index('if (!sessionManager.matches(actor))'))
        self.assertLess(s.index('if (!sessionManager.matches(actor))'),s.index('db.setTransactionSuccessful()'))
        self.assertLess(s.index('db.setTransactionSuccessful()'),s.index('sessionManager.clearSession()'))
