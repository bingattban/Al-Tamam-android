#!/usr/bin/env python3
"""Section B SQLite contract checks, including real v1->v2 migration shape.

Run: python3 tests/verify_section_b.py
Only Python 3 stdlib is required. This checks SQLite behavior on the host,
not compilation or runtime behavior of an Android APK.
"""
import re
import sqlite3
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
SRC = (ROOT / 'app/src/main/java/com/altamam/app/data/local/AlTamamDbHelper.kt').read_text()
REPO = (ROOT / 'app/src/main/java/com/altamam/app/data/AlTamamRepository.kt').read_text()


def create_schema(db):
    body = SRC.split('    fun createSchema(db: SQLiteDatabase) {', 1)[1].split('    private fun seedInitialData', 1)[0]
    statements = re.findall(r'db\.execSQL\((?:"""(.*?)"""\.trimIndent\(\)|"(.*?)")\)', body, re.S)
    assert len(statements) >= 15, f'Unexpectedly few CREATE statements: {len(statements)}'
    for triple, quoted in statements:
        db.execute((triple or quoted).strip())


def install_rules(db):
    stmts = re.findall(r'"""(CREATE TRIGGER IF NOT EXISTS.*?)"""', SRC, re.S)
    assert len(stmts) >= 16, f'Missing database triggers: {len(stmts)}'
    for statement in stmts:
        db.execute(statement.strip())
    return len(stmts)


def insert_seed(db):
    db.execute("INSERT INTO shifts(id,name,created_at,updated_at) VALUES ('sh1','الأول','t','t')")
    db.execute("INSERT INTO shifts(id,name,created_at,updated_at) VALUES ('sh2','الثاني','t','t')")
    for args in [
        ('status-present','present','موجود','م','#1565C0',1,0),
        ('status-pending','pending_confirm','بانتظار التأكيد','؟','#111111',1,1),
        ('custom','custom','أخرى','خ','#444444',0,0),
    ]:
        db.execute('''INSERT INTO statuses
          (id,code_key,name,symbol,color_hex,is_system,is_smart_pending,created_at,updated_at)
          VALUES (?,?,?,?,?,?,?,'t','t')''', args)
    for eid,code in [('emp1','100'),('emp2','200')]:
        db.execute('''INSERT INTO employees
          (id,employee_code,rank,full_name,shift_id,joined_date,created_at,updated_at)
          VALUES (?,?,'جندي','اسم رباعي تجريبي', 'sh1','2026-01-05','t','t')''',(eid,code))
        db.execute("INSERT INTO employee_code_registry VALUES (?,?, 't')", (code,eid))
    db.execute('''INSERT INTO employee_history
      (id,employee_id,effective_date,employee_code,full_name,rank,shift_id,
        shift_name_snapshot,changed_by_name,created_at)
      VALUES ('h1','emp1','2026-01-05','100','اسم رباعي تجريبي', 'جندي', 'sh1', 'الأول', 'النظام', 't')''')
    db.execute("INSERT INTO audit_logs(action_name,actor_name,target_display,created_at) VALUES ('created','النظام','x','t')")


class SectionBDatabaseTests(unittest.TestCase):
    def setUp(self):
        self.db = sqlite3.connect(':memory:')
        self.db.execute('PRAGMA foreign_keys=ON')
        create_schema(self.db)
        insert_seed(self.db)
        self.trigger_count = install_rules(self.db)

    def tearDown(self):
        self.db.close()

    def rejects(self, sql, args=()):
        with self.assertRaises(sqlite3.IntegrityError, msg=sql):
            self.db.execute(sql,args)

    def test_schema_has_b_columns_and_expected_triggers(self):
        self.assertGreaterEqual(self.trigger_count, 16)
        for table,col in [('employee_history','shift_name_snapshot'),
                          ('status_definition_history','text_color_hex'),
                          ('leave_permission_grants','is_frozen')]:
            fields=[r[1] for r in self.db.execute('PRAGMA table_info('+table+')')]
            self.assertIn(col, fields)

    def test_immutable_employee_id_and_soft_removal(self):
        self.rejects("UPDATE employees SET id='changed' WHERE id='emp1'")
        self.db.execute("UPDATE employees SET is_active=0,removed_date='2026-02-01' WHERE id='emp1'")
        self.assertEqual(self.db.execute("SELECT COUNT(*) FROM employee_history WHERE employee_id='emp1'").fetchone()[0],1)

    def test_employee_master_code_change_requires_registry_ownership(self):
        self.rejects("UPDATE employees SET employee_code='999' WHERE id='emp1'")
        self.db.execute("INSERT INTO employee_code_registry VALUES ('999','emp1','t')")
        self.db.execute("UPDATE employees SET employee_code='999' WHERE id='emp1'")
        self.assertEqual(self.db.execute("SELECT employee_code FROM employees WHERE id='emp1'").fetchone()[0],'999')
        self.rejects("DELETE FROM employees WHERE id='emp1'")

    def test_administrative_number_reserved_forever(self):
        self.rejects("UPDATE employee_code_registry SET employee_id='emp2' WHERE employee_code='100'")
        self.rejects("DELETE FROM employee_code_registry WHERE employee_code='100'")
        self.rejects("INSERT INTO employee_code_registry VALUES ('100','emp2','t')")

    def test_original_system_and_pending_status_immutable(self):
        self.rejects("UPDATE statuses SET name='edited' WHERE id='status-present'")
        self.rejects("DELETE FROM statuses WHERE id='status-pending'")
        self.db.execute("UPDATE statuses SET name='اختياري' WHERE id='custom'")

    def test_one_record_per_employee_and_day(self):
        row="INSERT INTO daily_attendance(id,employee_id,attendance_date,status_id,source_type,approved_at) VALUES (?,?,?,?,?,?)"
        self.db.execute(row,('a1','emp1','2026-01-06','status-present','manual','t'))
        self.rejects(row,('a2','emp1','2026-01-06','custom','manual','t'))
        self.rejects(row,('a3','unknown','2026-01-07','status-present','manual','t'))

    def test_pre_join_and_after_removal_dates_cannot_be_approved(self):
        row="""INSERT INTO daily_attendance
          (id,employee_id,attendance_date,status_id,source_type,approved_at)
          VALUES (?,?,?,?,?,?)"""
        self.rejects(row,('pre','emp1','2026-01-04','status-present','manual','t'))
        self.db.execute(row,('valid','emp1','2026-01-05','status-present','manual','t'))
        self.db.execute("UPDATE employees SET is_active=0, removed_date='2026-01-06' WHERE id='emp1'")
        self.rejects(row,('post','emp1','2026-01-07','status-present','manual','t'))
        self.rejects("UPDATE daily_attendance SET attendance_date='2026-01-07' WHERE id='valid'")

    def test_employee_and_status_history_are_append_only(self):
        self.rejects("UPDATE employee_history SET full_name='معدل' WHERE id='h1'")
        self.rejects("DELETE FROM employee_history WHERE id='h1'")
        self.db.execute("""INSERT INTO status_definition_history
          (id,status_id,effective_date,name,symbol,color_hex,created_at)
          VALUES ('s1','custom','2026-01-01','أخرى','خ','#444444','t')""")
        self.rejects("UPDATE status_definition_history SET name='معدل' WHERE id='s1'")
        self.db.execute("""INSERT INTO daily_attendance
          (id,employee_id,attendance_date,status_id,source_type,approved_at)
          VALUES ('a1','emp1','2026-01-06','custom','manual','t')""")
        self.rejects("DELETE FROM status_definition_history WHERE id='s1'")

    def test_unused_custom_status_may_be_deleted_safely(self):
        self.db.execute("""INSERT INTO status_definition_history
          (id,status_id,effective_date,name,symbol,color_hex,created_at)
          VALUES ('s1','custom','2026-01-01','أخرى','خ','#444444','t')""")
        self.db.execute("DELETE FROM status_definition_history WHERE status_id='custom'")
        self.db.execute("DELETE FROM statuses WHERE id='custom'")
        self.assertIsNone(self.db.execute("SELECT * FROM statuses WHERE id='custom'").fetchone())

    def test_historic_status_version_selection(self):
        for id,dt,name in [('s1','2026-01-01','قديمة'),('s2','2026-02-01','جديدة')]:
            self.db.execute("""INSERT INTO status_definition_history
            (id,status_id,effective_date,name,symbol,color_hex,created_at)
            VALUES (?,?,?,?,'خ','#444444','t')""",(id,'custom',dt,name))
        def name_at(dt):
            return self.db.execute("""SELECT name FROM status_definition_history
              WHERE status_id=? AND effective_date<=?
              ORDER BY effective_date DESC, created_at DESC, rowid DESC LIMIT 1""",('custom',dt)).fetchone()[0]
        self.assertEqual(name_at('2026-01-15'), 'قديمة')
        self.assertEqual(name_at('2026-02-15'), 'جديدة')
        self.assertEqual(self.db.execute("SELECT shift_name_snapshot FROM employee_history WHERE id='h1'").fetchone()[0],'الأول')
        self.db.execute("UPDATE shifts SET name='اسم الشفت المعدل' WHERE id='sh1'")
        self.assertEqual(self.db.execute("SELECT shift_name_snapshot FROM employee_history WHERE id='h1'").fetchone()[0],'الأول')

    def test_beneficiary_snapshot_freezes_after_approval(self):
        self.db.execute('''INSERT INTO leave_permission_grants(id,grant_type,scope_type,start_date,end_date,created_at)
          VALUES('g1','leave','shift_group','2026-02-01','2026-02-07','t')''')
        self.db.execute("INSERT INTO leave_permission_members VALUES ('g1','emp1')")
        self.db.execute("UPDATE leave_permission_grants SET is_frozen=1 WHERE id='g1'")
        self.rejects("INSERT INTO leave_permission_members VALUES ('g1','emp2')")
        self.rejects("DELETE FROM leave_permission_members WHERE grant_id='g1'")
        self.rejects("UPDATE leave_permission_grants SET end_date='2026-02-09' WHERE id='g1'")
        self.rejects("DELETE FROM leave_permission_grants WHERE id='g1'")
        self.db.execute("UPDATE employees SET shift_id='sh2' WHERE id='emp1'")
        self.assertEqual(self.db.execute("SELECT employee_id FROM leave_permission_members WHERE grant_id='g1'").fetchall(), [('emp1',)])

    def test_audit_entries_append_only(self):
        self.rejects('DELETE FROM audit_logs')
        self.rejects("UPDATE audit_logs SET action_name='changed'")
        self.db.execute("INSERT INTO audit_logs(action_name,actor_name,target_display,created_at) VALUES ('extra','النظام','x','t')")
        self.assertEqual(self.db.execute('SELECT COUNT(*) FROM audit_logs').fetchone()[0],2)

    def test_unknown_shift_and_missing_eligible_day(self):
        self.db.execute("UPDATE employees SET shift_id='sh2', imported_unknown_shift_name='موقع غير معروف' WHERE id='emp1'")
        self.assertEqual(self.db.execute("SELECT imported_unknown_shift_name FROM employees WHERE id='emp1'").fetchone()[0],'موقع غير معروف')
        gaps=self.db.execute('''SELECT id FROM employees e WHERE e.joined_date <= ?
          AND (e.removed_date IS NULL OR e.removed_date >= ?)
          AND NOT EXISTS (SELECT 1 FROM daily_attendance d
            WHERE d.employee_id=e.id AND d.attendance_date=?)''',('2026-01-07',)*3).fetchall()
        self.assertEqual(len(gaps),2)
        self.assertIn('getAttendanceGapsForDate',REPO)
        self.assertNotIn('"إدراج جديد في القوة", actor.id, actor.fullName, now',REPO)

    def test_migration_v1_keeps_existing_rows(self):
        old=sqlite3.connect(':memory:')
        old.execute('PRAGMA foreign_keys=ON')
        old.executescript((ROOT/'tests/fixtures/schema_v1.sql').read_text())
        old.execute("INSERT INTO shifts(id,name,created_at,updated_at) VALUES('sh1','الاسم القديم','t','t')")
        old.execute('''INSERT INTO employees(id,employee_code,rank,full_name,shift_id,joined_date,created_at,updated_at)
          VALUES('e1','1','جندي','اسم تجريبي رباعي','sh1','2020-01-01','t','t')''')
        old.execute('''INSERT INTO employee_history(id,employee_id,effective_date,employee_code,full_name,rank,shift_id,changed_by_name,created_at)
          VALUES('h1','e1','2020-01-01','1','اسم تجريبي رباعي','جندي','sh1','النظام','t')''')
        old.execute("INSERT INTO leave_permission_grants(id,grant_type,scope_type,start_date,end_date,created_at) VALUES('g1','leave','individual','2026-01-01','2026-01-03','t')")
        old.execute("INSERT INTO leave_permission_members VALUES ('g1','e1')")
        # Execute the actual SQL statements in AlTamamDbHelper.onUpgrade(), not a retyped imitation.
        upgrade_body = SRC.split('    override fun onUpgrade(', 1)[1].split('if (oldVersion < 3)', 1)[0]
        migration_statements = re.findall(r'db\.execSQL\((?:"""(.*?)"""|"(.*?)")\)', upgrade_body, re.S)
        self.assertEqual(len(migration_statements), 6)
        for triple, quoted in migration_statements:
            old.execute((triple or quoted).strip())
        for rule in re.findall(r'"""(CREATE TRIGGER IF NOT EXISTS.*?)"""',SRC,re.S):
            old.execute(rule)
        self.assertEqual(old.execute("SELECT shift_name_snapshot FROM employee_history WHERE id='h1'").fetchone()[0],'الاسم القديم')
        self.assertEqual(old.execute("SELECT is_frozen FROM leave_permission_grants WHERE id='g1'").fetchone()[0],1)
        with self.assertRaises(sqlite3.IntegrityError):
            old.execute("DELETE FROM leave_permission_members WHERE grant_id='g1'")
        self.assertEqual(old.execute('PRAGMA foreign_key_check').fetchall(),[])
        old.close()

    def test_explicit_restore_mode_is_temporary(self):
        self.db.execute("INSERT INTO system_meta VALUES ('integrity_restore_mode','1')")
        self.db.execute("DELETE FROM employee_history WHERE id='h1'")
        self.db.execute("DELETE FROM system_meta WHERE meta_key='integrity_restore_mode'")
        self.rejects('DELETE FROM audit_logs')


if __name__ == '__main__':
    unittest.main(verbosity=2)
