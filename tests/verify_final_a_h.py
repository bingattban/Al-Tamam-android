"""Regression guards against verified A-H source defects; not Android runtime tests."""
import unittest
import re
from contextlib import closing
import sqlite3
from verify_j07_membership import baseline, install_v7
from pathlib import Path
P=Path(__file__).resolve().parents[1]/'app/src/main/java/com/altamam/app'
R=(P/'data/AlTamamRepository.kt').read_text()
S=(P/'security/SecurityUtils.kt').read_text()
def body(text, a, b): return text.split(a,1)[1].split(b,1)[0]
class FinalAudit(unittest.TestCase):
    def test_profile_totals_are_actual_eligible_days_only(self):
        part=(P/'data/local/EmployeeReadQueries.kt').read_text().split('internal fun readEmployeeProfile(',1)[1]
        self.assertEqual(part.count('attendance_date BETWEEN ? AND ?'),2)
        self.assertGreaterEqual(part.count('arrayOf(emp.id, emp.joinedDate, actualEnd)'),2)
    def test_profile_queries_exclude_future_and_out_of_force(self):
        part=(P/'data/local/EmployeeReadQueries.kt').read_text().split('internal fun readEmployeeProfile(',1)[1]
        q=re.search(r'"""(\s*SELECT d\.\*.*?LIMIT 60\s*)"""',part,re.S).group(1)
        totals=re.search(r'"(SELECT status_id, COUNT\(\*\).*?GROUP BY status_id)"',part).group(1)
        with closing(sqlite3.connect(':memory:')) as db:
            baseline(db); install_v7(db)
            for i, date in enumerate(['2026-01-05','2026-01-06','2026-01-08']):
                db.execute("INSERT INTO daily_attendance(id,employee_id,attendance_date,status_id,source_type,approved_by_name,approved_at) VALUES(?, 'emp1', ?, 'status-present','manual','DEMO','t')",(str(i),date))
            args=('emp1','2026-01-05','2026-01-06')
            self.assertEqual(len(db.execute(q,args).fetchall()),2)
            self.assertEqual(db.execute(totals,args).fetchall(),[('status-present',2)])
    def test_local_package_has_no_inactive_upload_implementation(self):
        self.assertFalse((P/'data/remote/SupabaseClient.kt').exists())
        self.assertNotIn('android.permission.INTERNET',(P.parents[3]/'AndroidManifest.xml').read_text())
    def test_analytics_never_guesses_historical_shift(self):
        part=(P/'data/local/ReportingReadQueries.kt').read_text().split('internal fun buildAttendanceAnalytics(',1)[1]
        self.assertNotIn('?: fallbackShift',part)
        self.assertIn('شفت غير موثق تاريخيا',part)
    def test_local_settings_cannot_enable_cloud(self):
        part=body(R,'override fun saveAuthorizedSettings(', 'override fun logout(')
        self.assertIn('requireActiveSession()',part)
        self.assertIn('sessionManager.saveSettingsFor(actor, settings)',part)
        model=(P/'model/Models.kt').read_text().split('data class AppSettings(',1)[1].split('class DomainException',1)[0]
        for field in ('dataSourceMode','supabaseUrl','supabaseAnonKey'):
            self.assertNotIn(field,model)
    def test_settings_commit_before_success(self):
        part=body(S,'fun saveSettings(', 'fun markNotificationRead(')
        self.assertIn('.commit()',part)
        self.assertNotIn('.apply()',part)
    def test_calendar_comparison_uses_authorized_task(self):
        part=body((P/'ui/CalendarAnalyticsActivity.kt').read_text(),'private fun renderAnalytics()', 'private fun showAnalytics(')
        self.assertIn('runAuthorizedTask(',part)
        self.assertNotIn('analyticsExecutor.execute',part)
if __name__=='__main__': unittest.main()
