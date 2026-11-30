import unittest
from pathlib import Path
P=Path(__file__).resolve().parents[1]/'app/src/main/java/com/altamam/app'
R=(P/'data/AlTamamRepository.kt').read_text()
def section(a,b): return R.split(a,1)[1].split(b,1)[0]
class ReportingBackupChecks(unittest.TestCase):
    def test_alerts_are_read_only_snapshot(self):
        s=section('override fun getSmartNotifications()', 'override fun getAnalytics(')
        self.assertNotIn('runAutoRolloverIfNeeded()',s)
        self.assertIn('db.beginTransaction()',s)
        self.assertIn('verifyTransactionActor(db, actor)',s)
        self.assertIn('finally { db.endTransaction() }',s)
    def test_analytics_snapshot(self):
        s=section('override fun getAnalytics(', 'override fun createEncryptedBackup(')
        self.assertIn('db.beginTransaction()',s)
        self.assertIn('verifyTransactionActor(db, actor)',s)
        self.assertIn('finally { db.endTransaction() }',s)
    def test_verify_backup_exercises_actual_restore_constraints(self):
        s=section('override fun verifyBackup(', 'override fun verifyRestoreOperatorPassword(')
        self.assertIn('validateBackupInIsolation(payload, env.optInt("schema_version", -1))',s)
        self.assertIn('current.authVersion != actor.authVersion',s)
        self.assertIn('replaceBackupPayload',R)
        self.assertIn('SQLiteDatabase.create(null).use',R)
    def test_backup_size_symmetric(self):
        s=section('override fun createEncryptedBackup(', 'private fun replaceBackupPayload(')
        self.assertIn('encrypted.size > MAX_BACKUP_BYTES',s)
    def test_reports_and_analytics_use_actual_days(self):
        for a,b in [('override fun generateReports(', 'override fun getSmartNotifications('),('override fun getAnalytics(', 'override fun createEncryptedBackup(')]:
            self.assertIn('DateUtils.today()',section(a,b))
        self.assertIn('لا يمكن إعداد تقرير عن أيام مستقبلية',R)
        self.assertIn('لا يمكن تحليل أيام مستقبلية',R)
    def test_pending_dates_visible(self):
        for f in ('ui/ReportsActivity.kt','util/PdfReportExporter.kt'):
            self.assertNotIn('individualDates.isNotEmpty() && !', (P/f).read_text())
    def test_calendar_data_loaded_off_main_thread(self):
        s=(P/'ui/CalendarAnalyticsActivity.kt').read_text()
        self.assertIn('runAuthorizedTask(task = { repo.getMonthlyRoster(month',s)
        self.assertIn('runAuthorizedTask(task = { repo.getMonthlyRoster(month, employeeIdFilter = emp.id)',s)
        self.assertIn('model.finishCalendar(request, result)',s)
        vm=(P/'ui/state/CalendarAnalyticsViewModel.kt').read_text()
        self.assertIn('calendar !== request',vm)
        self.assertIn('analytics !== request',vm)
    def test_backup_file_picker_session_binding(self):
        s=(P/'ui/BackupActivity.kt').read_text()
        self.assertIn('private var createPicker: BackupRequest?',s)
        self.assertIn('private var openPicker: BackupRequest?',s)
        self.assertEqual(s.count('model.takeWork(request, ownerNow())'),3)
        vm=(P/'ui/state/BackupViewModel.kt').read_text()
        self.assertIn('owner == request.owner && owner == currentOwner',vm)
        self.assertGreaterEqual(s.count('requireOwner(owner)'),4)
        self.assertIn('openOutputStream(uri, "wt")',s)
if __name__=='__main__': unittest.main()
