"""Source contracts plus real host SQLite tests of guarded personnel writes."""
import sqlite3
from contextlib import closing
import re
import unittest
from pathlib import Path
from verify_j07_membership import baseline, install_v7, attendance

R = (Path(__file__).resolve().parents[1] / 'app/src/main/java/com/altamam/app/data/AlTamamRepository.kt').read_text()

def body(name):
    return R.split('override fun ' + name + '(', 1)[1].split('\n    override fun ', 1)[0]

class PersonnelTransactionGuards(unittest.TestCase):
    def ordered(self, name, *tokens):
        code = body(name)
        positions = [code.index(token) for token in tokens]
        self.assertEqual(positions, sorted(positions), name)

    def test_add_validates_and_reads_back_inside_transaction(self):
        self.ordered('addEmployee', 'beginAuditedTransaction(db)', 'verifyTransactionActor(db, actor)', 'val codeExists', 'readDuplicateFullName(db, name, null)', 'db.insertOrThrow("employees"', 'db.insertOrThrow("employee_history"', 'insertAuditLog', 'val result = getEmployeeByIdInternal', 'verifyTransactionActor(db, actor)\n            db.setTransactionSuccessful()', 'return result', 'endAuditedTransaction(db)')

    def test_update_uses_live_record_and_reads_back_before_commit(self):
        self.ordered('updateEmployee', 'beginAuditedTransaction(db)', 'verifyTransactionActor(db, actor)', 'val live =', 'live.version != expectedVersion', 'val codeConflict', 'readDuplicateFullName(db, name, employeeId)', 'val rowsUpdated', 'if (rowsUpdated != 1)', 'db.insertOrThrow("employee_history"', 'insertAuditLog', 'val result = getEmployeeByIdInternal', 'verifyTransactionActor(db, actor)\n            db.setTransactionSuccessful()', 'return result')
        self.assertNotIn('existing.', body('updateEmployee'))

    def test_remove_checks_affected_row_before_count_and_audit(self):
        self.ordered('removeEmployeesFromForce', 'verifyTransactionActor(db, actor)', 'emp.version != expectedVersions[empId]', 'val updated = db.update', 'if (updated != 1)', 'removedCount++', 'insertAuditLog', 'sessionManager.matches(actor)', 'db.setTransactionSuccessful()')

    def test_rejoin_revalidates_session_before_commit(self):
        self.ordered('rejoinEmployee', 'beginAuditedTransaction(db)', 'INSERT INTO excluded_attendance', 'db.delete("daily_attendance"', 'db.insertOrThrow("employee_membership_periods"', 'if (updated!=1)', 'db.insertOrThrow("employee_history"', 'insertAuditLog', 'val result = getEmployeeByIdInternal', 'verifyTransactionActor(db, actor)', 'db.setTransactionSuccessful()')

    def test_guarded_updates_reject_stale_and_inactive_rows(self):
        for name in ('updateEmployee', 'removeEmployeesFromForce'):
            with self.subTest(name=name):
                predicate = re.search(r'"(id = \? AND version = \? AND is_active = 1)"', body(name)).group(1)
                with closing(sqlite3.connect(':memory:')) as db, db:
                    db.execute('CREATE TABLE employees(id TEXT PRIMARY KEY,version INTEGER,is_active INTEGER,rank TEXT)')
                    db.executemany('INSERT INTO employees VALUES(?,?,?,?)', [('active',2,1,'old'),('inactive',2,0,'old')])
                    sql = 'UPDATE employees SET rank=?,version=version+1 WHERE ' + predicate
                    for employee, version in [('active',1),('inactive',2),('missing',2)]:
                        self.assertEqual(db.execute(sql, ('new',employee,version)).rowcount, 0)
                    self.assertEqual(db.execute(sql, ('new','active',2)).rowcount, 1)
                    self.assertEqual(db.execute(sql, ('again','active',2)).rowcount, 0)
                    self.assertEqual(db.execute('SELECT rank,version FROM employees WHERE id="active"').fetchone(), ('new',3))

    def test_bulk_removal_rolls_back_membership_when_second_row_stale(self):
        db = sqlite3.connect(':memory:')
        try:
            baseline(db); install_v7(db); attendance(db,'preserved','2026-01-08'); db.commit()
            before = db.execute('SELECT id,is_active,removed_date,version FROM employees ORDER BY id').fetchall()
            periods = db.execute('SELECT * FROM employee_membership_periods ORDER BY employee_id,start_date').fetchall()
            predicate = re.search(r'"(id = \? AND version = \? AND is_active = 1)"', body('removeEmployeesFromForce')).group(1)
            sql = 'UPDATE employees SET is_active=0,removed_date=?,version=version+1 WHERE ' + predicate
            with self.assertRaises(ValueError):
                with db:
                    self.assertEqual(db.execute(sql, ('2026-01-10','emp1',before[0][3])).rowcount,1)
                    if db.execute(sql, ('2026-01-10','emp2',-1)).rowcount != 1:
                        raise ValueError('stale second row')
            self.assertEqual(db.execute('SELECT id,is_active,removed_date,version FROM employees ORDER BY id').fetchall(),before)
            self.assertEqual(db.execute('SELECT * FROM employee_membership_periods ORDER BY employee_id,start_date').fetchall(),periods)
            self.assertEqual(db.execute('SELECT id FROM daily_attendance WHERE id="preserved"').fetchone(),('preserved',))
            self.assertEqual(db.execute('PRAGMA foreign_key_check').fetchall(),[])
        finally:
            db.close()
