"""I closure regressions: host SQLite and source wiring; not Android UI tests."""
import unittest, sqlite3
from verify_section_b import ROOT, create_schema, insert_seed, install_rules
from verify_f_close import apply_v5
from verify_section_g import install_v6
from verify_j07_membership import install_v7
P=ROOT/'app/src/main/java/com/altamam/app'
class FinalChecks(unittest.TestCase):
    def test_individual_calendar_uses_same_monthly_projection(self):
        s=(P/'ui/CalendarAnalyticsActivity.kt').read_text()
        self.assertIn('repo.getMonthlyRoster(month, employeeIdFilter = emp.id)',s)
        self.assertIn('rosterRow?.daySymbol(dNum)',s)
        self.assertNotIn('repo.getEmployeeAttendanceInRange(',s)
        self.assertNotIn('isoDay >= emp.joinedDate',s)
    def test_monthly_filter_by_immutable_id(self):
        s=(P/'data/AlTamamRepository.kt').read_text().split('override fun getMonthlyRoster(',1)[1].split('override fun previewDailyApprovalConflicts(',1)[0]
        self.assertIn('employeeIdFilter: String?',s)
        self.assertIn('employeeIdFilter?.let',s)
        self.assertIn('loadMonthlyAttendance(db, startDate, endDate, employeeIdFilter)',s)
    def test_profile_period_uses_atomic_snapshot(self):
        s=(P/'data/AlTamamRepository.kt').read_text().split('override fun getEmployeePeriodDetails(',1)[1].split('override fun getSmartNotifications(',1)[0]
        self.assertIn('db.beginTransaction()',s)
        self.assertIn('generateReports(',s)
        self.assertIn('getEmployeeAttendanceInRange(',s)
        self.assertIn('verifyTransactionActor(db, actor)',s)
        self.assertIn('db.endTransaction()',s)
        self.assertIn('repo.getEmployeePeriodDetails(employeeId, from, to)',(P/'ui/EmployeeProfileDialog.kt').read_text())
    def test_range_read_excludes_days_outside_force(self):
        s=(P/'data/local/ReportingReadQueries.kt').read_text().split('internal fun readEmployeeAttendanceRange(',1)[1].split('internal fun buildEmployeeReports(',1)[0]
        self.assertIn('JOIN employees e ON e.id = d.employee_id',s)
        self.assertIn('p.start_date<=d.attendance_date',s)
        self.assertIn('p.end_date>=d.attendance_date',s)
        d=sqlite3.connect(':memory:')
        try:
            create_schema(d); insert_seed(d); install_rules(d); apply_v5(d); install_v6(d); install_v7(d)
            # Execute the production SQL against actual stored attendance, not an approximation.
            d.execute('PRAGMA foreign_keys=ON')
            d.executemany("INSERT INTO daily_attendance(id,employee_id,attendance_date,status_id,source_type,approved_at) VALUES(?, 'emp1', ?, 'status-present', 'manual', 't')", [('d20','2026-01-20'),('d21','2026-01-21')])
            d.execute("UPDATE employees SET is_active=0, removed_date='2026-01-20' WHERE id='emp1'")
            q=s.split('db.rawQuery(',1)[1].split('"""',2)[1]
            result=d.execute(q,('emp1','2026-01-05','2026-01-31')).fetchall()
            self.assertEqual([r[0] for r in result], ['d20'])
            self.assertEqual(d.execute("SELECT COUNT(*) FROM daily_attendance WHERE employee_id='emp1'").fetchone()[0],2)
        finally: d.close()
    def test_invalid_backup_constraint_error_is_safe_and_fixture_wired(self):
        s=(P/'data/AlTamamRepository.kt').read_text().split('private fun validateBackupInIsolation(',1)[1].split('override fun verifyBackup(',1)[0]
        self.assertIn('catch (e: DomainException)',s)
        self.assertIn('لم تتغير البيانات الحالية',s)
        t=(ROOT/'app/src/androidTest/java/com/altamam/app/RepositoryAttendanceChecks.kt').read_text()
        self.assertIn('repo.restoreEncryptedBackup(badDate',t)
        self.assertIn('repo.getEmployeePeriodDetails(b.id',t)
        self.assertIn('employeeIdFilter = c.id',t)
if __name__=='__main__': unittest.main()
