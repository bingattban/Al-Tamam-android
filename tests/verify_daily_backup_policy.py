"""Source wiring regressions; Android provider/job execution are separate device gates."""
from pathlib import Path
import unittest
ROOT=Path(__file__).resolve().parents[1]/'app/src/main'
P=ROOT/'java/com/altamam/app'
R=(P/'data/AlTamamRepository.kt').read_text()
S=(P/'security/DailyBackupStore.kt').read_text()
A=(P/'AlTamamApp.kt').read_text()
J=(P/'util/DailyBackupJob.kt').read_text()
U=(P/'ui/BackupActivity.kt').read_text()
class DailyBackupPolicy(unittest.TestCase):
    def test_credentials_and_export_are_privileged(self):
        for name in ('configureDailyBackup','dailyBackupStatus','readDailyBackup'):
            body=R.split('override fun '+name+'(',1)[1].split('\n    override fun ',1)[0]
            self.assertIn('requireRole(UserRole.SUPER_ADMIN)',body)
        self.assertIn('AndroidKeyStore',S)
        self.assertIn('cipher.iv + cipher.doFinal(plain)',S)
        self.assertNotIn('SharedPreferences',S)
    def test_verified_snapshot_is_published_before_retention(self):
        body=R.split('internal fun runTrustedDailyBackup()',1)[1].split('override fun createEncryptedBackup',1)[0]
        self.assertIn('dailyBackups.forDay(day).isFile',body)
        self.assertIn('beginAuditedTransaction(db)',body)
        self.assertLess(body.index('validateBackupInIsolation'),body.index('dailyBackups.save(day, encrypted)'))
        self.assertIn('encodeBackup(payload, null, passphrase)',body)
        self.assertLess(S.index('atomicWrite(forDay(day), encrypted)'),S.index('copies().drop(7)'))
        self.assertIn('out.fd.sync()',S)
        self.assertIn('ATOMIC_MOVE',S)
    def test_scheduling_and_foreground_recovery(self):
        self.assertIn('DailyBackupJob.ensureScheduled(this)',A)
        self.assertLess(A.index('localRepository.runTrustedScheduledRollover()'), A.index('localRepository.runTrustedDailyBackup()'))
        self.assertIn('getPendingJob(JOB_ID)',J)
        self.assertIn('.setPersisted(true)',J)
        self.assertIn('.setPeriodic(DAY_MS',J)
        self.assertIn('jobFinished(params, failed)',J)
        self.assertIn('android.permission.BIND_JOB_SERVICE',(ROOT/'AndroidManifest.xml').read_text())
    def test_daily_separate_from_safety(self):
        self.assertIn('"daily_backups"',S)
        self.assertIn('safetyBackupFiles().drop(3)',R)
        self.assertIn('for (index in 0..6)',U)
        self.assertIn('repo.readDailyBackup(safetyIndex)',U)
