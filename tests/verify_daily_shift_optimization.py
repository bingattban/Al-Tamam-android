"""Exercise production shift/leave SQL against the actual local SQLite fixture."""
import sqlite3
import unittest
from benchmark_sqlite_baseline import fixture, sql, Q, TARGET, P

SHIFT = sql('local/RepositoryReadQueries.kt', 'internal fun readActiveShiftEmployees(')
LEAVE = sql('local/DailyApprovalReadQueries.kt', 'internal fun hasApprovalExistingLeave(')
REPO = (P / 'AlTamamRepository.kt').read_text()

class DailyShiftOptimization(unittest.TestCase):
    def setUp(self):
        self.db = sqlite3.connect(':memory:')
        self.addCleanup(self.db.close)
        fixture(self.db, 500)

    def test_shift_rows_match_old_filter(self):
        old = self.db.execute(Q['active']).fetchall()
        self.assertEqual(len(old), 500)
        total = 0
        for shift in ('sh1', 'sh2', 'not-real', "' OR 1=1 --"):
            expected = [tuple(r) for r in old if r['shift_id'] == shift]
            actual = [tuple(r) for r in self.db.execute(SHIFT, (shift,))]
            self.assertEqual(expected, actual)
            total += len(actual)
        self.assertEqual(total, 500)

    def test_leave_batch_matches_legacy_with_duplicates_and_chunk_boundary(self):
        ids = [f'emp{i}' for i in range(1, 501)] + ['emp1', 'unknown']
        def legacy(ids, start, end):
            return any(self.db.execute('SELECT 1 FROM daily_attendance WHERE employee_id=? AND attendance_date BETWEEN ? AND ? AND status_id=? LIMIT 1', (i,start,end,'status-leave')).fetchone() is not None for i in ids)
        def batch(ids, start, end):
            unique = list(dict.fromkeys(ids)); count = 0
            for i in range(0,len(unique),400):
                chunk = unique[i:i+400]; count += 1
                q = LEAVE.replace('$marks', ','.join('?' for _ in chunk))
                if self.db.execute(q, (*chunk,start,end,'status-leave')).fetchone(): return True, count
            return False, count
        self.assertEqual(batch(ids,TARGET,TARGET), (False,2))
        self.db.execute("UPDATE daily_attendance SET status_id='status-leave', grant_id=NULL WHERE employee_id='emp500' AND attendance_date=?", (TARGET,))
        for selection,start,end in [(ids,TARGET,TARGET),(ids,'2026-01-05','2026-01-06'),([],TARGET,TARGET),(['emp500','emp500'],TARGET,TARGET),(['emp1'],TARGET,TARGET)]:
            self.assertEqual(batch(selection,start,end)[0], legacy(selection,start,end))
        self.assertEqual(batch(ids,TARGET,TARGET), (True,2))

    def test_wiring_keeps_transaction_and_role_guard(self):
        body = REPO.split('override fun approveDailyStatus(',1)[1]
        self.assertIn('actor.role == UserRole.SUPERVISOR && hasApprovalExistingLeave(db, targetIds, startDateStr, effectiveEnd)', body)
        self.assertIn('readActiveShiftEmployees(db, leaveScopeShiftId)', body)
        self.assertIn('latestIds != previewIds', body)
        gaps = REPO.split('override fun getAttendanceGapsForDate(',1)[1].split('// =========================================================================',1)[0]
        self.assertLess(gaps.index('val actor = requireActiveSession()'),gaps.index('db.rawQuery('))
        self.assertLess(gaps.index('db.rawQuery('),gaps.index('verifyTransactionActor(db, actor)'))
        self.assertLess(gaps.index('verifyTransactionActor(db, actor)'),gaps.index('return result'))

if __name__ == '__main__': unittest.main()
