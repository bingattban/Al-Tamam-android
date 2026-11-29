"""Source wiring and host SQLite checks for the approved root-only deletion policy."""
import sqlite3
import unittest
from pathlib import Path
P=Path(__file__).resolve().parents[1]/'app/src/main/java/com/altamam/app'
R=(P/'data/AlTamamRepository.kt').read_text()
U=(P/'ui/AuditLogActivity.kt').read_text()
H=(P/'data/local/AlTamamDbHelper.kt').read_text()
A=(P/'data/local/AuditLogQueries.kt').read_text()
V=(P/'ui/state/AuditLogViewModel.kt').read_text()
class AuditDeletionPolicy(unittest.TestCase):
    def test_delete_is_single_row_reauthenticated_and_atomic(self):
        s=R.split('override fun deleteAuditLog(',1)[1].split('// 15. ENCRYPTED BACKUP',1)[0]
        for token in ('requireRole(UserRole.SUPER_ADMIN)', '!actor.isProtectedRoot', 'authenticatedWrite(db, actor)', 'verifyRestoreOperatorPassword(operatorPassword)', 'verifyTransactionActor(db, actor)', 'writeAuditDeletionMarker', 'db.delete("audit_logs", "id=?"', 'finally', 'integrity_restore_mode', 'insertAuditLog(db, "حذف سجل عملية"'):
            self.assertIn(token,s)
        self.assertLess(s.index('verifyRestoreOperatorPassword'),s.index('writeAuditDeletionMarker'))
        self.assertLess(s.index('writeAuditDeletionMarker'),s.index('db.delete("audit_logs"'))
        self.assertLess(s.index('db.delete("audit_logs"'),s.index('insertAuditLog'))
    def test_ui_root_only_with_password_and_confirmation(self):
        self.assertIn('user.role == UserRole.SUPER_ADMIN && user.isProtectedRoot', V)
        self.assertIn('!s.canDelete', V)
        self.assertIn('model.beginDeletion(request, ownerNow(), password.isNotEmpty())', U)
        for t in ('if (canDelete) Box','PasswordVisualTransformation()','تأكيد الحذف','repo.deleteAuditLog(entry.id, currentPassword)'):
            self.assertIn(t,U)
    def test_restore_preserves_local_markers_and_consumes_counts(self):
        s=R.split('private fun replaceBackupPayload(',1)[1].split('private fun validateBackupInIsolation(',1)[0]
        self.assertLess(s.index('auditDeletionMarkers(db)'),s.index('db.delete(table'))
        self.assertIn('maxOf(count, incomingDeletions[key] ?: 0)',s)
        self.assertLess(A.index('counts[key] = remaining - 1'),A.index('deletedCounts[marker] = deleted - 1'))
        self.assertLess(A.index('deletedCounts[marker] = deleted - 1'),A.index('db.insertOrThrow("audit_logs"'))
        self.assertIn('SecurityUtils.sha256Hex(buildString',A)
    def test_sql_trigger_and_rollback(self):
        db=sqlite3.connect(':memory:')
        self.addCleanup(db.close)
        db.executescript('CREATE TABLE system_meta(meta_key TEXT PRIMARY KEY, meta_value TEXT); CREATE TABLE audit_logs(id INTEGER PRIMARY KEY, event TEXT); INSERT INTO audit_logs VALUES (1,"a"),(2,"b");')
        trigger=H.split('"""CREATE TRIGGER IF NOT EXISTS trg_audit_no_delete',1)[1].split('"""',1)[0]
        db.execute('CREATE TRIGGER IF NOT EXISTS trg_audit_no_delete'+trigger)
        with self.assertRaises(sqlite3.IntegrityError):
            db.execute('DELETE FROM audit_logs WHERE id=1')
        db.rollback()
        with self.assertRaises(sqlite3.IntegrityError):
            with db:
                db.execute("INSERT INTO system_meta VALUES ('audit_deleted_sha256:test','1')")
                db.execute("INSERT INTO system_meta VALUES ('integrity_restore_mode','1')")
                db.execute('DELETE FROM audit_logs WHERE id=1')
                db.execute("DELETE FROM system_meta WHERE meta_key='integrity_restore_mode'")
                db.execute('INSERT INTO audit_logs VALUES(2,"duplicate")')
        self.assertEqual(db.execute('SELECT * FROM audit_logs ORDER BY id').fetchall(),[(1,'a'),(2,'b')])
        self.assertEqual(db.execute('SELECT * FROM system_meta').fetchall(),[])
        with db:
            db.execute("INSERT INTO system_meta VALUES ('audit_deleted_sha256:test','1')")
            db.execute("INSERT INTO system_meta VALUES ('integrity_restore_mode','1')")
            db.execute('DELETE FROM audit_logs WHERE id=1')
            db.execute("DELETE FROM system_meta WHERE meta_key='integrity_restore_mode'")
            db.execute('INSERT INTO audit_logs VALUES(3,"deletion recorded")')
        with self.assertRaises(sqlite3.IntegrityError):
            db.execute('DELETE FROM audit_logs WHERE id=2')
        self.assertEqual(db.execute('SELECT * FROM audit_logs ORDER BY id').fetchall(),[(2,'b'),(3,'deletion recorded')])
if __name__=='__main__': unittest.main()
