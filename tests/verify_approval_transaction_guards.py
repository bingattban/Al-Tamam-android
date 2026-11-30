"""Source ordering contracts and host SQLite rollback scenarios, not device tests."""
import sqlite3
import unittest
from pathlib import Path
from verify_j07_membership import baseline, install_v7, grant, attendance

R = (Path(__file__).resolve().parents[1] / 'app/src/main/java/com/altamam/app/data/AlTamamRepository.kt').read_text()

def body(name):
    return R.split('override fun ' + name + '(', 1)[1].split('\n    override fun ', 1)[0]

class ApprovalTransactionGuards(unittest.TestCase):
    def test_targets_status_and_timestamp_read_inside_write_transaction(self):
        b = body('approveDailyStatus')
        tokens = ('beginAuditedTransaction(db)', 'verifyTransactionActor(db, actor)', 'val commitToday',
                  'val status = getStatusByIdInternal', 'val targetEmployees', 'dailyApprovalSignature(',
                  'validateApprovalMembership', 'val now = DateUtils.nowEventTimestamp()',
                  'db.insertOrThrow("leave_permission_grants"', 'upsertDailyAttendanceRow(', 'db.setTransactionSuccessful()')
        self.assertEqual([b.index(t) for t in tokens], sorted(b.index(t) for t in tokens))

    def test_group_exact_preview_members_equal_write_targets(self):
        b = body('approveDailyStatus')
        guard = 'previewIds.size != expectedGroupEmployeeIds.size || latestIds != previewIds || targetIds.toSet() != previewIds'
        self.assertLess(b.index(guard), b.index('db.insertOrThrow("leave_permission_grants"'))

    def test_preview_result_read_before_final_guard(self):
        b = body('previewDailyApproval')
        self.assertLess(b.index('val result = DailyApprovalPreview'), b.rindex('verifyTransactionActor(db, actor)'))
        self.assertLess(b.rindex('verifyTransactionActor(db, actor)'), b.index('db.setTransactionSuccessful()'))

    def test_quick_batch_checks_official_date_after_last_row(self):
        b = body('commitQuickAttendance')
        self.assertLess(b.index('else approveDailyStatus('), b.rindex('if (DateUtils.todayStr() != fresh.officialToday)'))
        self.assertLess(b.rindex('if (DateUtils.todayStr() != fresh.officialToday)'), b.index('db.setTransactionSuccessful()'))

    def test_grant_limits_precede_materialization_and_writes(self):
        b = body('approveDailyStatus')
        self.assertLess(b.index('validateGrantPilotLimits(start, end, 1)'), b.index('DateUtils.datesBetweenInclusive(start, end)'))
        self.assertLess(b.index('validateGrantPilotLimits(start, end, targetEmployees.size)'), b.index('dailyApprovalSignature('))
        self.assertLess(b.index('validateGrantPilotLimits(start, end, targetEmployees.size)'), b.index('db.insertOrThrow("leave_permission_grants"'))
        for name in ('previewDailyApproval', 'previewDailyApprovalConflicts', 'previewDailyStatusReplacements'):
            self.assertIn('validateGrantPilotLimits(', body(name))
        self.assertIn('DateUtils.isWithinGrantPilotLimits(day, DateUtils.parseDate(end), 1)', R)

    def test_grant_limit_constants_match_cloud(self):
        root = Path(__file__).resolve().parents[1]
        dates = (root / 'app/src/main/java/com/altamam/app/util/DateUtils.kt').read_text()
        cloud = (root / 'server/schema_grant_sync.sql').read_text()
        for value in ('memberCount !in 1..500', 'days in 1L..366L', 'days * memberCount <= 20_000L'):
            self.assertIn(value, dates)
        for value in ('cardinality(p_members) not between 1 and 500', 'day_count > 366', 'day_count::bigint * cardinality(p_members) > 20000'):
            self.assertIn(value, cloud)

    def test_conflicting_second_grant_rolls_back_first_and_attendance(self):
        db = sqlite3.connect(':memory:'); self.addCleanup(db.close)
        baseline(db); install_v7(db)
        grant(db,'existing','2026-01-10','2026-01-12','emp2'); db.commit()
        with self.assertRaises(sqlite3.IntegrityError):
            with db:
                grant(db,'first','2026-01-10','2026-01-12','emp1')
                attendance(db,'first-day','2026-01-10','first')
                grant(db,'overlap','2026-01-11','2026-01-13','emp2')
        self.assertEqual(db.execute('SELECT id FROM leave_permission_grants').fetchall(), [('existing',)])
        self.assertEqual(db.execute('SELECT grant_id,employee_id FROM leave_permission_members').fetchall(), [('existing','emp2')])
        self.assertEqual(db.execute('SELECT id FROM daily_attendance').fetchall(), [])
        self.assertEqual(db.execute('PRAGMA foreign_key_check').fetchall(), [])

    def test_stale_daily_version_rolls_back_earlier_change(self):
        db = sqlite3.connect(':memory:'); self.addCleanup(db.close)
        baseline(db); install_v7(db)
        attendance(db,'a','2026-01-10'); attendance(db,'b','2026-01-11'); db.commit()
        before = db.execute('SELECT id,version,status_id FROM daily_attendance ORDER BY id').fetchall()
        with self.assertRaises(ValueError):
            with db:
                sql = 'UPDATE daily_attendance SET version=version+1 WHERE id = ? AND version = ?'
                self.assertEqual(db.execute(sql,('a',before[0][1])).rowcount,1)
                if db.execute(sql,('b',-1)).rowcount != 1: raise ValueError('stale')
        self.assertEqual(db.execute('SELECT id,version,status_id FROM daily_attendance ORDER BY id').fetchall(),before)

if __name__ == '__main__': unittest.main()
