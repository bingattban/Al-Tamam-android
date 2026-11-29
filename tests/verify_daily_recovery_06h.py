"""Publication journal wiring and real SQLite transaction model, not Android instrumentation."""
from pathlib import Path
import sqlite3
from contextlib import closing
import unittest
P = Path(__file__).resolve().parents[1] / 'app/src/main/java/com/altamam/app'
R = (P/'data/AlTamamRepository.kt').read_text()
B = (P/'data/local/BackupPayloadQueries.kt').read_text()
S = (P/'security/DailyBackupStore.kt').read_text()
J = (P/'data/local/DailyBackupJournal.kt').read_text()
class DailyRecovery(unittest.TestCase):
    def test_intent_before_file_then_reconcile_then_prune(self):
        s=R.split('internal fun runTrustedDailyBackup()',1)[1].split('override fun createEncryptedBackup',1)[0]
        self.assertLess(s.index('reconcileDailyPublications()'),s.index('dailyBackups.forDay(day).isFile'))
        self.assertLess(s.index('markDailyPublication'),s.index('dailyBackups.save(day, encrypted)'))
        self.assertLess(s.index('dailyBackups.save(day, encrypted)'),s.rindex('reconcileDailyPublications()'))
        self.assertLess(s.rindex('reconcileDailyPublications()'),s.index('dailyBackups.prune()'))
        self.assertLess(s.index('dailyBackups.prune()'),s.index('dailyBackupFailed = false'))
    def test_audit_and_marker_removal_share_transaction(self):
        s=R.split('private fun reconcileDailyPublications()',1)[1].split('internal fun runTrustedDailyBackup()',1)[0]
        for a,b in zip(('beginAuditedTransaction','checkDailyPublication','insertAuditLog','clearDailyPublication','setTransactionSuccessful'),('checkDailyPublication','insertAuditLog','clearDailyPublication','setTransactionSuccessful','endAuditedTransaction')):
            self.assertLess(s.index(a),s.index(b))
        self.assertIn('== 1',J)
    def test_journal_local_to_device(self):
        self.assertIn('substr(meta_key,1,?)<>?',B)
        self.assertIn('startsWith(DAILY_PENDING_PREFIX)',B)
        self.assertIn('if (preserveLiveAudit) dailyPendingPublications(db)',R)
        self.assertIn('for ((day, digest) in liveDailyPublications) markDailyPublication(db, day, digest)',R)
    def test_pruning_reports_failure(self):
        self.assertIn('check(delete(old) || !old.exists())',S)
        self.assertIn('checkNotNull(folder.listFiles())',S)
    def test_directory_durability_before_publication_ack(self):
        atomic=S.split('private fun atomicWrite',1)[1]
        self.assertLess(atomic.index('out.fd.sync()'), atomic.index('Files.move'))
        self.assertLess(atomic.index('Files.move'), atomic.index('syncBackupDirectory(folder)'))
        self.assertLess(J.index('BackupByteLimits.sha256File'), J.index('syncDirectory(parent)'))
        self.assertLess(J.index('syncDirectory(parent)'), J.index('return true'))
    def test_safety_snapshot_durable_before_prune(self):
        safety=R.split('private fun savePreRestoreSafetyBackup',1)[1].split('override fun readPreRestoreSafetyBackup',1)[0]
        self.assertLess(safety.index('Files.move'), safety.index('syncBackupDirectory'))
        self.assertLess(safety.index('syncBackupDirectory'), safety.index('safetyBackupFiles().drop(3)'))
    def test_sqlite_transaction_model(self):
        with closing(sqlite3.connect(':memory:')) as db:
            db.executescript('CREATE TABLE system_meta(meta_key TEXT PRIMARY KEY,meta_value TEXT NOT NULL); CREATE TABLE audit_logs(day TEXT);')
            key='daily_backup_pending:2026-11-27'
            db.execute('INSERT INTO system_meta VALUES (?,?)',(key,'digest')); db.commit()
            # Simulate interruption after audit insertion but before journal removal/commit.
            with self.assertRaises(RuntimeError):
                with db:
                    db.execute('INSERT INTO audit_logs VALUES (?)',(key,))
                    raise RuntimeError('interrupted')
            self.assertEqual(db.execute('SELECT COUNT(*) FROM audit_logs').fetchone()[0],0)
            self.assertEqual(db.execute('SELECT COUNT(*) FROM system_meta').fetchone()[0],1)
            for _ in range(2):
                with db:
                    if db.execute('SELECT 1 FROM system_meta WHERE meta_key=?',(key,)).fetchone():
                        db.execute('INSERT INTO audit_logs VALUES (?)',(key,))
                        db.execute('DELETE FROM system_meta WHERE meta_key=?',(key,))
            self.assertEqual(db.execute('SELECT COUNT(*) FROM audit_logs').fetchone()[0],1)
            self.assertEqual(db.execute('SELECT COUNT(*) FROM system_meta').fetchone()[0],0)
