#!/usr/bin/env python3
"""D07-D10 closure: source assertions plus actual disposable SQLite overlap query tests.
Does not prove Android APK UI/build; invoke Kotlin gap analyzer separately.
"""
import sqlite3
import unittest
from pathlib import Path
from verify_section_b import create_schema, insert_seed, install_rules

ROOT = Path(__file__).resolve().parents[1]
SRC = ROOT/'app/src/main/java/com/altamam/app'
REPO = (SRC/'data/AlTamamRepository.kt').read_text()
CAL = (SRC/'ui/CalendarAnalyticsActivity.kt').read_text()
DAILY = (SRC/'ui/DailyAttendanceActivity.kt').read_text()
MAIN = (SRC/'ui/MainActivity.kt').read_text()
GAP = (SRC/'util/AttendanceGapAnalyzer.kt').read_text()

class DClosure(unittest.TestCase):
    def setUp(self):
        self.db=sqlite3.connect(':memory:')
        self.db.execute('PRAGMA foreign_keys=ON')
        create_schema(self.db)
        insert_seed(self.db)
        install_rules(self.db)
    def tearDown(self): self.db.close()
    def test_no_attendance_percentage_anywhere_in_ui_or_models(self):
        for name in ('ui/CalendarAnalyticsActivity.kt','model/Models.kt','ui/HomeFragment.kt'):
            txt=(SRC/name).read_text()
            self.assertNotIn('نسبة الحضور',txt)
            self.assertNotIn('attendanceRate',txt)
            self.assertNotIn('attendancePercent',txt)
    def test_comparison_has_independent_start_and_end_ranges(self):
        for phrase in ('compareStartA','compareEndA','compareStartB','compareEndB',
                       'repo.getAnalytics(aStart, aEnd, shift, employee)',
                       'repo.getAnalytics(bStart, bEnd, shift, employee)',
                       'summary.missingEligibleDays','comparison.missingEligibleDays'):
            self.assertIn(phrase,CAL)
        self.assertIn('secondByShift = comparison.byShift.associateBy', CAL)
        self.assertIn('firstByShift = summary.byShift.associateBy', CAL)
    def test_historical_gap_scan_is_complete_and_off_ui_thread(self):
        projection=(SRC/'data/local/NotificationProjection.kt').read_text()
        self.assertIn('SELECT e.id, e.employee_code, e.full_name',projection)
        self.assertIn('ORDER BY e.id, p.start_date, d.attendance_date',projection)
        self.assertIn('AttendanceGapAnalyzer',projection)
        self.assertIn('lastEligible',GAP)
        self.assertIn('runAuthorizedTask(',MAIN)
        self.assertIn('verifySessionOrRedirect()',MAIN)
        self.assertNotIn('notificationExecutor',MAIN)
        self.assertNotIn('for (day in listOf(today.minusDays(1), today))',REPO)
    def test_preapproval_conflict_preview_and_atomic_recheck(self):
        self.assertIn('repo.previewDailyApproval(',DAILY)
        self.assertIn('val conflicts = previewDailyApprovalConflicts(',REPO)
        self.assertIn('val replacements = previewDailyStatusReplacements(',REPO)
        self.assertIn('fun previewDailyStatusReplacements(',REPO)
        self.assertIn('d.status_id <> ?',REPO)
        self.assertIn('تعارض مع إجازة أو إذن معتمد',DAILY)
        self.assertIn('expectedGroupEmployeeIds',DAILY)
        self.assertIn('fun previewDailyApprovalConflicts(',REPO)
        self.assertIn('db.beginTransaction()',REPO)
        self.assertIn('readApprovalGrantConflictDates(db, targetIds, startDateStr, effectiveEnd)',REPO)
        self.assertIn('findGrantCovering(db, emp.id, dStr)',REPO)
    def test_overlap_query_actual_sqlite_data(self):
        self.db.execute("INSERT INTO leave_permission_grants(id,grant_type,scope_type,start_date,end_date,created_at) VALUES ('grant','leave','individual','2026-03-04','2026-03-07','t')")
        self.db.execute("INSERT INTO leave_permission_members(grant_id,employee_id) VALUES ('grant','emp1')")
        def overlaps(ids,start,end):
            qs=','.join('?' for _ in ids)
            return self.db.execute(f'''SELECT e.full_name,g.grant_type,g.start_date,g.end_date
            FROM leave_permission_members m JOIN leave_permission_grants g ON g.id=m.grant_id
            JOIN employees e ON e.id=m.employee_id WHERE m.employee_id IN ({qs})
            AND g.start_date <= ? AND g.end_date >= ?''',[*ids,end,start]).fetchall()
        self.assertEqual(len(overlaps(['emp1'],'2026-03-07','2026-03-09')),1) # inclusive
        self.assertEqual(len(overlaps(['emp1'],'2026-03-01','2026-03-04')),1)
        self.assertEqual(len(overlaps(['emp1'],'2026-03-08','2026-03-09')),0)
        self.assertEqual(len(overlaps(['emp2'],'2026-03-04','2026-03-06')),0)
        self.assertEqual(len(overlaps(['emp1','emp2'],'2026-03-05','2026-03-06')),1)
    def test_existing_daily_records_are_exposed_to_preview_without_modification(self):
        self.db.execute("INSERT INTO daily_attendance(id,employee_id,attendance_date,status_id,source_type,approved_at) VALUES('r1','emp1','2026-01-06','status-present','manual','t')")
        self.db.execute("INSERT INTO daily_attendance(id,employee_id,attendance_date,status_id,source_type,approved_at) VALUES('r2','emp2','2026-01-06','custom','manual','t')")
        def replacements(status):
            return self.db.execute('''SELECT e.full_name, COUNT(*), MIN(d.attendance_date), MAX(d.attendance_date)
                FROM daily_attendance d JOIN employees e ON e.id=d.employee_id
                WHERE d.employee_id IN (?,?) AND d.attendance_date BETWEEN ? AND ? AND d.status_id <> ?
                GROUP BY d.employee_id,e.full_name ORDER BY e.full_name''',
                ('emp1','emp2','2026-01-06','2026-01-06',status)).fetchall()
        self.assertEqual(len(replacements('status-present')),1)
        self.assertEqual(len(replacements('custom')),1)
        self.assertEqual(self.db.execute('SELECT COUNT(*) FROM daily_attendance').fetchone()[0],2)

    def test_historical_scan_sql_handles_removed_employees(self):
        self.db.execute("UPDATE employees SET is_active=0, removed_date='2026-01-08' WHERE id='emp1'")
        self.db.execute("INSERT INTO daily_attendance(id,employee_id,attendance_date,status_id,source_type,approved_at) VALUES('rec','emp1','2026-01-06','status-present','manual','t')")
        rows=self.db.execute('''SELECT e.id,d.attendance_date FROM employees e
           LEFT JOIN daily_attendance d ON d.employee_id=e.id AND d.attendance_date>=e.joined_date
             AND d.attendance_date <= ? AND (e.removed_date IS NULL OR d.attendance_date <= e.removed_date)
           WHERE e.joined_date <= ? ORDER BY e.id,d.attendance_date''',('2026-01-10','2026-01-10')).fetchall()
        self.assertIn(('emp1','2026-01-06'),rows)
        self.assertIn(('emp2',None),rows)
    def test_backup_restore_checks_kept_unchanged(self):
        for phrase in ('inspectEncryptedBackup','db.beginTransaction()',
                       'PRAGMA foreign_key_check','PRAGMA quick_check',
                       'sessionManager.clearSession()'):
            self.assertIn(phrase,REPO)

if __name__=='__main__': unittest.main(verbosity=2)
