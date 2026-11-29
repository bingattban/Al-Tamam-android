"""Phase 05H wiring plus actual SQLite append-only/rollback guards."""
import re
from contextlib import closing
import sqlite3
import unittest
from pathlib import Path

P = Path(__file__).resolve().parents[1] / 'app/src/main/java/com/altamam/app/data'
A = (P / 'local/AuditLogQueries.kt').read_text()
B = (P / 'local/BackupPayloadQueries.kt').read_text()
R = (P / 'AlTamamRepository.kt').read_text()
H = (P / 'local/AlTamamDbHelper.kt').read_text()


class Audit05H(unittest.TestCase):
    def test_validate_after_hash_before_restoration(self):
        section = B.split('internal fun inspectEncryptedBackup(', 1)[1]
        self.assertLess(section.index('constantTimeHexEquals'), section.index('validateBackupAuditRows(payload.getJSONArray("audit_logs"))'))
        restore = R.split('override fun restoreEncryptedBackup(', 1)[1]
        self.assertLess(restore.index('inspectEncryptedBackup'), restore.index('beginAuditedTransaction(db)'))
        self.assertLess(restore.index('validateBackupInIsolation'), restore.index('beginAuditedTransaction(db)'))

    def test_merge_validates_before_db_and_preserves_content_identity(self):
        merge = A.split('internal fun mergeBackupAudit(', 1)[1]
        self.assertLess(merge.index('validateBackupAuditRows(incoming)'), merge.index('db.rawQuery'))
        self.assertIn('val key = parseBackupAuditEvent(row)', merge)
        self.assertIn('columns.forEachIndexed', merge)
        self.assertNotIn('values.put("id"', merge)
        self.assertIn('return AuditMergeSummary(matched, suppressed, imported)', merge)

    def test_restore_digest_and_counts_are_in_same_transaction_as_merge(self):
        restore = R.split('override fun restoreEncryptedBackup(', 1)[1].split('// INTERNAL HELPERS',1)[0]
        self.assertLess(restore.index('val auditSummary = checkNotNull(replaceBackupPayload'), restore.index('insertAuditLog(db, "استعادة نسخة احتياطية", actor'))
        log = restore.split('insertAuditLog(db, "استعادة نسخة احتياطية", actor',1)[1].split('db.setTransactionSuccessful()',1)[0]
        for field in ('env.getString("sha256")', 'auditSummary.matched', 'auditSummary.suppressed', 'auditSummary.imported'):
            self.assertIn(field, log)

    def test_actual_append_only_guards_also_reject_replace(self):
        with closing(sqlite3.connect(':memory:')) as db, db:
            self.assertIn('PRAGMA recursive_triggers = ON', H)
            db.executescript('PRAGMA recursive_triggers=ON; CREATE TABLE system_meta(meta_key TEXT PRIMARY KEY,meta_value TEXT); CREATE TABLE audit_logs(id INTEGER PRIMARY KEY, action_name TEXT); INSERT INTO audit_logs VALUES(1,"original");')
            for name in ('trg_audit_no_update', 'trg_audit_no_delete'):
                trigger = re.search(r'"""(CREATE TRIGGER IF NOT EXISTS '+name+r'\b.*?)"""', H, re.S).group(1)
                db.execute(trigger)
            for sql in ('UPDATE audit_logs SET action_name="modified" WHERE id=1', 'DELETE FROM audit_logs WHERE id=1', 'INSERT OR REPLACE INTO audit_logs VALUES(1,"forged")'):
                with self.assertRaises(sqlite3.IntegrityError):
                    db.execute(sql)
            self.assertEqual(db.execute('SELECT * FROM audit_logs').fetchall(), [(1, 'original')])
            db.execute('INSERT INTO audit_logs VALUES(2,"new")')
            self.assertEqual(db.execute('SELECT COUNT(*) FROM audit_logs').fetchone(), (2,))

    def test_actual_rollback_keeps_original_audit_on_failed_restore(self):
        with closing(sqlite3.connect(':memory:')) as db, db:
            db.executescript('CREATE TABLE audit_logs(id INTEGER PRIMARY KEY, action_name TEXT); CREATE TABLE payload(id INTEGER PRIMARY KEY); INSERT INTO audit_logs VALUES(1,"original"); INSERT INTO payload VALUES(1);')
            with self.assertRaises(sqlite3.IntegrityError):
                with db:
                    db.execute('INSERT INTO audit_logs VALUES(2,"imported")')
                    db.execute('INSERT INTO audit_logs VALUES(3,"restore summary")')
                    db.execute('INSERT INTO payload VALUES(1)')
            self.assertEqual(db.execute('SELECT * FROM audit_logs').fetchall(), [(1, 'original')])


if __name__ == '__main__':
    unittest.main()
