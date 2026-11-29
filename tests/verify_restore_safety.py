"""Source wiring and SQLite regression checks; Android instrumentation covers actual repository."""
import sqlite3
import unittest
from pathlib import Path
ROOT=Path(__file__).resolve().parents[1]/'app/src/main/java/com/altamam/app'
R=(ROOT/'data/AlTamamRepository.kt').read_text()
U=(ROOT/'ui/BackupActivity.kt').read_text()
A=(ROOT/'data/local/AuditLogQueries.kt').read_text()
class RestoreSafety(unittest.TestCase):
    def test_snapshot_precedes_replacement_inside_transaction(self):
        s=R.split('override fun restoreEncryptedBackup(',1)[1].split('// INTERNAL HELPERS',1)[0]
        for a,b in [('beginAuditedTransaction(db)','verifyRestoreOperatorPassword(operatorPassword)'),('verifyRestoreOperatorPassword(operatorPassword)','savePreRestoreSafetyBackup(db, actor, safetyPassphrase)'),('savePreRestoreSafetyBackup(db, actor, safetyPassphrase)','replaceBackupPayload(db, payload'),('replaceBackupPayload(db, payload','db.setTransactionSuccessful()')]:
            self.assertLess(s.index(a),s.index(b))
        self.assertIn('preserveLiveAudit = true',s)
        self.assertIn('safetyPassphrase.length < 6',s)
    def test_encrypted_atomic_private_snapshot_and_role(self):
        s=R.split('private fun safetyBackupFile()',1)[1].split('private fun replaceBackupPayload(',1)[0]
        for token in ('context.noBackupFilesDir','encodeBackup(captureBackupPayload(db), actor, passphrase)','out.fd.sync()','ATOMIC_MOVE','requireRole(UserRole.SUPER_ADMIN)','current.authVersion != actor.authVersion'):
            self.assertIn(token,s)
        self.assertIn('repo.readPreRestoreSafetyBackup(safetyIndex)',U)
        self.assertIn('requireOwner(owner)',U)
    def test_three_recovery_slots(self):
        self.assertIn("safetyBackupFiles().drop(3).asReversed()",R)
        self.assertIn("index !in 0..2",R)
        self.assertIn("Math.addExact",R)
        self.assertIn("for (index in 0..2)",U)
        self.assertLess(R.index("out.fd.sync()"),R.index("safetyBackupFiles().drop(3)"))
    def test_live_audit_not_replaced_and_missing_imported(self):
        s=R.split('private fun replaceBackupPayload(',1)[1].split('private fun validateBackupInIsolation(',1)[0]
        self.assertEqual(s.count('if (preserveLiveAudit && table == "audit_logs") continue'),2)
        self.assertIn('if (preserveLiveAudit) {',s)
        self.assertIn('mergeBackupAudit(db, payload.getJSONArray("audit_logs"))',s)
        self.assertLess(s.index('writeAuditDeletionMarker(db, key, maxOf'),s.index('mergeBackupAudit(db, payload.getJSONArray'))
        self.assertIn('counts[key] = (counts[key] ?: 0) + 1',A)
        self.assertIn('counts[key] = remaining - 1',A)
        self.assertIn('db.insertOrThrow("audit_logs", null, values)',A)
    def test_restore_failure_rolls_back_data_and_audit_insertions(self):
        db=sqlite3.connect(':memory:')
        self.addCleanup(db.close)
        db.executescript('CREATE TABLE employees(id TEXT PRIMARY KEY); CREATE TABLE audit_logs(id INTEGER PRIMARY KEY AUTOINCREMENT, event TEXT); INSERT INTO employees VALUES ("before"); INSERT INTO audit_logs(event) VALUES ("prior");')
        with self.assertRaises(sqlite3.IntegrityError):
            with db:
                db.execute('DELETE FROM employees')
                db.execute('INSERT INTO employees VALUES ("after")')
                db.execute('INSERT INTO audit_logs(event) VALUES ("restored event")')
                db.execute('INSERT INTO employees VALUES ("after")')
        self.assertEqual(db.execute('SELECT * FROM employees').fetchall(), [('before',)])
        self.assertEqual(db.execute('SELECT * FROM audit_logs').fetchall(), [(1,'prior')])
if __name__=='__main__': unittest.main()
