"""Real host SQLite V7 integrity, transactional rollback and WAL isolation checks."""
import re
import sqlite3
import tempfile
import unittest
from contextlib import closing
from pathlib import Path
from verify_j07_membership import baseline, install_v7, attendance, remove, rejoin, CHECKS
from verify_section_b import ROOT

LOCAL = ROOT / 'app/src/main/java/com/altamam/app/data/local'


def validate_membership(db):
    for sql in CHECKS:
        if db.execute(sql).fetchone():
            raise sqlite3.IntegrityError('V7 membership validation failure')


def configure(db):
    db.execute('PRAGMA foreign_keys=ON')
    db.execute('PRAGMA recursive_triggers=ON')


class Database06B(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.path = Path(self.tmp.name) / 'isolated.db'
        self.db = sqlite3.connect(self.path, timeout=0.1)
        self.addCleanup(self.db.close)
        self.assertEqual(self.db.execute('PRAGMA journal_mode=WAL').fetchone(), ('wal',))
        baseline(self.db)
        install_v7(self.db)
        for sql in re.findall(r'"((?:CREATE|DROP) INDEX [^"]+)"', (LOCAL/'PerformanceIndexesV7.kt').read_text()):
            self.db.execute(sql)
        self.db.execute('PRAGMA user_version=7')
        self.db.commit()

    def clean(self):
        validate_membership(self.db)
        self.assertEqual(self.db.execute('PRAGMA foreign_key_check').fetchall(), [])
        self.assertEqual(self.db.execute('PRAGMA integrity_check').fetchall(), [('ok',)])
        self.assertEqual(self.db.execute("SELECT count(*) FROM system_meta WHERE meta_key='integrity_restore_mode'").fetchone(), (0,))

    def test_pre_join_period_rejected_and_restore_rolled_back(self):
        # A disjoint older interval previously passed V7.validate despite the original period existing.
        before = self.db.execute('SELECT * FROM employee_membership_periods ORDER BY employee_id,start_date').fetchall()
        with self.assertRaisesRegex(sqlite3.IntegrityError, 'V7 membership'):
            with self.db:
                self.db.execute("INSERT INTO system_meta VALUES('integrity_restore_mode','1')")
                self.db.execute("INSERT INTO employee_membership_periods VALUES('emp1','2026-01-01','2026-01-04')")
                validate_membership(self.db)
        self.assertEqual(self.db.execute('SELECT * FROM employee_membership_periods ORDER BY employee_id,start_date').fetchall(), before)
        self.clean()

    def test_privileged_update_cannot_leave_overlapping_history(self):
        with self.db:
            remove(self.db, '2026-01-10')
            rejoin(self.db, '2026-01-20')
        with self.assertRaisesRegex(sqlite3.IntegrityError, 'V7 membership'):
            with self.db:
                self.db.execute("INSERT INTO system_meta VALUES('integrity_restore_mode','1')")
                self.db.execute("UPDATE employee_membership_periods SET end_date='2026-01-20' WHERE employee_id='emp1' AND start_date='2026-01-05'")
                validate_membership(self.db)
        self.assertEqual(self.db.execute("SELECT end_date FROM employee_membership_periods WHERE employee_id='emp1' AND start_date='2026-01-05'").fetchone(), ('2026-01-10',))
        self.clean()

    def test_adjacent_valid_periods_and_legacy_future_rows(self):
        with self.db:
            attendance(self.db, 'future', '2026-01-12')
            remove(self.db, '2026-01-10')
        self.clean()  # Legacy future rows on removed employees are deliberately preserved.
        with self.db:
            rejoin(self.db, '2026-01-11')
        self.assertEqual(self.db.execute("SELECT id FROM excluded_attendance WHERE id='future'").fetchone(), ('future',))
        self.clean()

    def test_duplicate_attendance_rolls_back_entire_batch(self):
        with self.assertRaises(sqlite3.IntegrityError):
            with self.db:
                attendance(self.db, 'a1', '2026-01-06')
                self.db.execute("INSERT INTO system_meta VALUES('batch_marker','1')")
                attendance(self.db, 'a2', '2026-01-06')
        self.assertEqual(self.db.execute('SELECT count(*) FROM daily_attendance').fetchone(), (0,))
        self.assertIsNone(self.db.execute("SELECT 1 FROM system_meta WHERE meta_key='batch_marker'").fetchone())
        self.clean()

    def test_foreign_key_violation_rolls_back_prior_write(self):
        with self.assertRaises(sqlite3.IntegrityError):
            with self.db:
                attendance(self.db, 'a1', '2026-01-06')
                self.db.execute("INSERT INTO employee_code_registry VALUES('999','missing','t')")
        self.assertEqual(self.db.execute('SELECT count(*) FROM daily_attendance').fetchone(), (0,))
        self.clean()

    def test_wal_reader_snapshot_and_single_writer(self):
        with closing(sqlite3.connect(self.path, timeout=0.05)) as reader:
            configure(reader)
            reader.execute('BEGIN')
            self.assertEqual(reader.execute('SELECT count(*) FROM daily_attendance').fetchone(), (0,))
            self.db.execute('BEGIN IMMEDIATE')
            attendance(self.db, 'a1', '2026-01-06')
            with closing(sqlite3.connect(self.path, timeout=0.05)) as rival:
                configure(rival)
                with self.assertRaisesRegex(sqlite3.OperationalError, 'locked'):
                    rival.execute('BEGIN IMMEDIATE')
            self.db.commit()
            self.assertEqual(reader.execute('SELECT count(*) FROM daily_attendance').fetchone(), (0,))
            reader.commit()
            self.assertEqual(reader.execute('SELECT count(*) FROM daily_attendance').fetchone(), (1,))
            with self.assertRaises(sqlite3.IntegrityError):
                with reader:
                    attendance(reader, 'duplicate', '2026-01-06')
        self.clean()

    def test_indexes_and_persisted_constraints(self):
        with closing(sqlite3.connect(self.path)) as reopened:
            configure(reopened)
            self.assertEqual(reopened.execute('PRAGMA user_version').fetchone(), (7,))
            for name, table, columns in [
                ('idx_lpg_end_start','leave_permission_grants',['end_date','start_date']),
                ('idx_emp_shift_active','employees',['shift_id','is_active']),
                ('idx_daily_status_date','daily_attendance',['status_id','attendance_date']),
            ]:
                self.assertIn(name, [r[1] for r in reopened.execute(f'PRAGMA index_list({table})')])
                self.assertEqual([r[2] for r in reopened.execute(f'PRAGMA index_info({name})')], columns)
            with self.assertRaises(sqlite3.IntegrityError):
                reopened.execute("DELETE FROM employees WHERE id='emp1'")
            self.assertEqual(reopened.execute('PRAGMA integrity_check').fetchall(), [('ok',)])
        self.clean()

    def test_restore_calls_validation_before_clearing_privilege(self):
        helper = (LOCAL/'AlTamamDbHelper.kt').read_text().split('fun finishPrivilegedRestore(', 1)[1].split('private fun reconcileAdministrativeNumbers', 1)[0]
        self.assertLess(helper.index('MembershipV7.validate(db)'), helper.index('db.delete("system_meta"'))
        self.assertIn('if (legacyMembership) MembershipV7.migrateLegacy(db)', helper)


if __name__ == '__main__':
    unittest.main()
