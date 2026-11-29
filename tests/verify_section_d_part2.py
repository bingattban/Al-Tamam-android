#!/usr/bin/env python3
"""D05-D10 regression checks. SQLite roundtrips use disposable LOCAL DB only.
These do NOT exercise Android APK UI or call the Kotlin restore method.
"""
from pathlib import Path
import re
import sqlite3
import unittest
from verify_section_b import create_schema, install_rules, insert_seed

ROOT=Path(__file__).resolve().parents[1]
BASE=ROOT/'app/src/main/java/com/altamam/app'
def source(relative):return (BASE/relative).read_text()
R=source('data/AlTamamRepository.kt')
SEC=source('security/SecurityUtils.kt')
M=source('model/Models.kt')
SET=source('ui/SettingsFragment.kt')
PROFILE=source('util/UiHelper.kt') + source('ui/EmployeeProfileDialog.kt')
CAL=source('ui/CalendarAnalyticsActivity.kt')
BACK=source('ui/BackupActivity.kt')

TABLES=['system_meta','shifts','statuses','status_definition_history','employees',
        'employee_code_registry','employee_history','users','leave_permission_grants',
        'leave_permission_members','daily_attendance','audit_logs']

def snapshot(db):
    db.row_factory=sqlite3.Row
    return {t:[dict(x) for x in db.execute(f'SELECT * FROM {t}')] for t in TABLES}

def destructive_restore(db, data, inject_error=False):
    """Equivalent SQLite transaction order/guard to repository; NEVER runs on user's DB."""
    db.execute('BEGIN')
    try:
        db.execute("INSERT OR REPLACE INTO system_meta VALUES('integrity_restore_mode','1')")
        for t in reversed(TABLES):db.execute('DELETE FROM '+t)
        db.execute("INSERT OR REPLACE INTO system_meta VALUES('integrity_restore_mode','1')")
        for t in TABLES:
            for row in data[t]:
                cols=list(row)
                db.execute(f"INSERT INTO {t} ({','.join(cols)}) VALUES ({','.join(['?']*len(cols))})",tuple(row.values()))
        if inject_error:raise sqlite3.IntegrityError('forced failure')
        db.execute("DELETE FROM system_meta WHERE meta_key='integrity_restore_mode'")
        if db.execute('PRAGMA foreign_key_check').fetchall():
            raise sqlite3.IntegrityError('invalid foreign key')
        if db.execute('PRAGMA quick_check').fetchone()[0]!='ok':
            raise sqlite3.IntegrityError('invalid database')
        db.commit()
    except Exception:
        db.rollback()
        raise

class DPart2(unittest.TestCase):
    def test_d05_preferences_password_and_linked_employee(self):
        for phrase in ('linkedEmployeeId','getEmployeeProfile','changeOwnPassword','notificationDurationSeconds',
                       'notificationSoundEnabled','autoLogoutMinutes','saveAuthorizedSettings'):
            self.assertIn(phrase,SET + source('ui/state/SettingsViewModel.kt'))
        self.assertIn('Snackbar.make(',PROFILE)
    def test_d06_profile_uses_actual_period_logs_and_history(self):
        self.assertIn('val from = request.from', PROFILE)
        self.assertIn('val to = request.to', PROFILE)
        self.assertIn('getEmployeePeriodDetails(employeeId, from, to)',PROFILE)
        self.assertIn('profile.history',PROFILE)
        self.assertIn('repo.getEmployeePeriodDetails',PROFILE)
        self.assertIn('showEmployeeProfileDialog',PROFILE)
    def test_d07_alert_integrity_and_expiring(self):
        for phrase in ('"pending_', '"expiring_', '"integrity_', '"unassigned_', 'isRead = id in readIds'):
            self.assertIn(phrase,source('data/local/NotificationProjection.kt'))
    def test_d08_statuses_and_shift_calendar_dates(self):
        self.assertIn('repo.getMonthlyRoster(',CAL)
        self.assertIn('repo.getMonthlyRoster(month, employeeIdFilter = emp.id)',CAL)
        self.assertIn('r.outsideSelectedShiftDays',CAL)
        self.assertIn('val status = r.dayStatuses[day]',CAL)
        self.assertIn('DayBadge(symbol, status',CAL)
    def test_d09_no_unapproved_percentage_and_counts(self):
        self.assertNotIn('attendancePercent',M)
        self.assertNotIn('attendanceRate',M)
        self.assertNotIn('نسبة الحضور',CAL)
        self.assertIn('compareStartA',CAL)
        self.assertIn('compareStartB',CAL)
        self.assertIn('missingEligibleDays',M)
        queries=source('data/local/ReportingReadQueries.kt')
        self.assertIn('history.statusAt(base, dStr)',queries)
        self.assertIn('AnalyticsHistorySnapshot.load(db, startDateStr, endDateStr, statuses, employeeIdFilter)',queries)
        self.assertIn('employeeIdFilter',R)
        self.assertIn('knownRecords',queries)
    def test_d10_cloud_never_called(self):
        for x in (BACK,SET):self.assertNotIn('SupabaseClient(',x)
    def test_d10_restore_requires_reauth_and_phrase(self):
        for x in ('verifyRestoreOperatorPassword(operatorPassword)','PRAGMA foreign_key_check',
                  'PRAGMA quick_check','db.setTransactionSuccessful()', 'inspectEncryptedBackup',
                  'dbHelper.finishPrivilegedRestore(db, legacyMembership = schemaVersion < 7)', 'sessionManager.clearSession()'):
            self.assertIn(x,R)
        self.assertIn('phrase.trim() != "استعادة"',BACK)
        self.assertIn('"كلمة مرور حسابك الحالي"',BACK)
    def test_d10_backward_compatible_encryption_header(self):
        self.assertIn('ALTAMAM2',SEC)
        self.assertIn('ALTAMAM1',SEC)
        self.assertIn('210000',SEC)
        self.assertIn('MAX_BACKUP_BYTES',R)
        self.assertIn('getJSONArray(table)',R)
    def test_d10_disposable_sqlite_restore_roundtrip_and_rollback(self):
        db=sqlite3.connect(':memory:')
        try:
            db.execute('PRAGMA foreign_keys=ON')
            create_schema(db)
            insert_seed(db)
            install_rules(db)
            db.execute("INSERT INTO users(id,username,internal_email,password_hash,full_name,role,is_protected_root,created_at,updated_at) VALUES('root','superadmin','superadmin@bingattban.com','hash','الإدارة العامة','super_admin',1,'t','t')")
            db.execute("INSERT INTO daily_attendance(id,employee_id,attendance_date,status_id,source_type,approved_at) VALUES('a1','emp1','2026-01-06','status-present','manual','t')")
            db.commit()
            initial=snapshot(db)
            db.execute("UPDATE employees SET rank='عريف' WHERE id='emp1'")
            db.commit()
            destructive_restore(db, initial)
            self.assertEqual(snapshot(db), initial)
            db.execute("UPDATE employees SET rank='نقيب' WHERE id='emp1'")
            db.commit()
            before=snapshot(db)
            with self.assertRaises(sqlite3.IntegrityError):
                destructive_restore(db, initial, inject_error=True)
            self.assertEqual(snapshot(db), before, 'failed restore must preserve preexisting DB')
            broken={t:[dict(r) for r in rows] for t,rows in initial.items()}
            broken['daily_attendance'][0]['employee_id']='ghost-employee'
            with self.assertRaises(sqlite3.IntegrityError):destructive_restore(db,broken)
            self.assertEqual(snapshot(db),before,'invalid reference must preserve original')
        finally:db.close()

if __name__=='__main__':unittest.main(verbosity=2)
