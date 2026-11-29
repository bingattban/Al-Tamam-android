"""Real SQLite V5 tests; old test suite remains a V4 regression baseline."""
import re, sqlite3, tempfile, unittest
from pathlib import Path
from verify_section_b import create_schema, insert_seed, install_rules, ROOT, SRC
from verify_section_f04_f06 import migrate

SOURCE = ROOT/'app/src/main/java/com/altamam/app/data/local/FoundationV5.kt'

def apply_v5(db):
    src=SOURCE.read_text()
    rules=re.findall(r'"(\w+)" to """(.*?)"""',src,re.S)
    for table, invalid in rules:
        if db.execute(f"SELECT 1 FROM {table} r WHERE {invalid.replace('NEW.', 'r.')} LIMIT 1").fetchone():
            raise sqlite3.IntegrityError(f'legacy integrity violation: {table}')
    if db.execute('PRAGMA foreign_key_check').fetchone(): raise sqlite3.IntegrityError('foreign key violation')
    statements=src.split('val statements = listOf(',1)[1].split('statements.forEach',1)[0]
    for sql in re.findall(r'"""(.*?)"""',statements,re.S): db.execute(sql.strip())
    for table, invalid in rules:
        for event in ('INSERT','UPDATE'):
            db.execute(f"CREATE TRIGGER IF NOT EXISTS trg_v5_{table}_{event.lower()} BEFORE {event} ON {table} WHEN {invalid} BEGIN SELECT RAISE(ABORT, 'invalid {table} values'); END")

class V5(unittest.TestCase):
    def setUp(self):
        self.tmp=tempfile.TemporaryDirectory(); self.path=Path(self.tmp.name)/'demo.db'
        self.db=sqlite3.connect(self.path); self.db.execute('PRAGMA foreign_keys=ON'); self.db.execute('PRAGMA recursive_triggers=ON')
        create_schema(self.db); insert_seed(self.db); install_rules(self.db); self.db.commit()
        with self.db: apply_v5(self.db); self.db.execute('PRAGMA user_version=5')
    def tearDown(self): self.db.close(); self.tmp.cleanup()
    def reject(self,sql):
        with self.assertRaises(sqlite3.IntegrityError): self.db.execute(sql)
    def test_invalid_employee_dates_and_flags(self):
        for change in ["joined_date='2026-02-30'", "joined_date='2026-1-05'", "is_active=2", "version=0", "removed_date='2026-01-01',is_active=0"]:
            self.reject('UPDATE employees SET '+change+" WHERE id='emp1'")
    def test_valid_leap_date(self):
        self.db.execute("UPDATE employees SET removed_date='2028-02-29',is_active=0 WHERE id='emp1'")
    def test_invalid_status_and_user(self):
        self.reject("UPDATE statuses SET is_archived=3 WHERE id='custom'")
        self.reject("INSERT INTO users(id,username,internal_email,password_hash,full_name,role,is_active,created_at,updated_at) VALUES('u','test','test@bingattban.com','hash','Test','admin',2,'t','t')")
    def test_invalid_grant_and_attendance(self):
        self.reject("INSERT INTO leave_permission_grants(id,grant_type,scope_type,start_date,end_date,created_at) VALUES('g','leave','individual','2026-01-10','2026-01-09','t')")
        self.reject("INSERT INTO leave_permission_grants(id,grant_type,scope_type,source_shift_id,start_date,end_date,created_at) VALUES('g','leave','shift_group','missing','2026-01-10','2026-01-11','t')")
        self.reject("INSERT INTO daily_attendance(id,employee_id,attendance_date,status_id,source_type,approved_at) VALUES('a','emp1','2026-02-30','status-present','manual','t')")
        self.reject("INSERT INTO daily_attendance(id,employee_id,attendance_date,status_id,source_type,approved_at) VALUES('a','emp1','2026-01-10','status-present','unknown','t')")
    def test_import_atomic_and_linked(self):
        with self.db:
            self.db.execute("INSERT INTO import_runs VALUES('r','actor','2026-11-25T17:00:00+03:00',2,1,1)")
            self.db.execute("INSERT INTO import_row_results VALUES('r',2,'imported','emp1','ok')")
            self.db.execute("INSERT INTO import_row_results VALUES('r',3,'rejected',NULL,'duplicate')")
            self.db.execute("INSERT INTO audit_logs(action_name,actor_name,target_display,created_at,transaction_id) VALUES('import','actor','r','2026-11-25T17:00:00+03:00','r')")
        self.reject("INSERT INTO import_row_results VALUES('r',4,'imported','missing','ok')")
        self.reject("INSERT INTO import_row_results VALUES('r',2,'rejected',NULL,'duplicate')")
        self.reject("INSERT INTO import_row_results VALUES('r',5,'imported',NULL,'bad')")
        self.db.close(); self.db=sqlite3.connect(self.path)
        self.assertEqual(self.db.execute("SELECT COUNT(*) FROM import_row_results WHERE run_id='r'").fetchone()[0],2)
        self.assertEqual(self.db.execute("SELECT COUNT(*) FROM audit_logs WHERE transaction_id='r'").fetchone()[0],1)
        self.assertEqual(self.db.execute('PRAGMA foreign_key_check').fetchall(),[])
    def test_legacy_invalid_upgrade_rolls_back(self):
        db=sqlite3.connect(':memory:')
        create_schema(db); insert_seed(db); db.execute("UPDATE employees SET version=0 WHERE id='emp1'"); db.commit()
        db.execute('PRAGMA user_version=4')
        with self.assertRaises(sqlite3.IntegrityError):
            with db: apply_v5(db); db.execute('PRAGMA user_version=5')
        self.assertEqual(db.execute('PRAGMA user_version').fetchone(),(4,))
        self.assertEqual(db.execute("SELECT version FROM employees WHERE id='emp1'").fetchone(),(0,))
        self.assertNotIn('transaction_id',[r[1] for r in db.execute('PRAGMA table_info(audit_logs)')]); db.close()
    def test_import_cannot_append_or_mutate_completed_batch(self):
        self.db.execute("INSERT INTO import_runs VALUES('r','actor','t',1,1,0)")
        self.db.execute("INSERT INTO import_row_results VALUES('r',2,'imported','emp1','ok')")
        self.reject("INSERT INTO import_row_results VALUES('r',3,'imported','emp2','extra')")
        self.reject("UPDATE import_row_results SET details='changed' WHERE run_id='r'")
        self.reject("DELETE FROM import_runs WHERE id='r'")
    def test_v1_through_v5_preserves_real_history(self):
        db=sqlite3.connect(':memory:'); db.execute('PRAGMA foreign_keys=ON')
        try:
            db.executescript((ROOT/'tests/fixtures/schema_v1.sql').read_text())
            db.execute("INSERT INTO shifts(id,name,created_at,updated_at) VALUES('sh1','قديم','t','t')")
            db.execute("INSERT INTO employees(id,employee_code,rank,full_name,shift_id,joined_date,created_at,updated_at) VALUES('e','100','جندي','اسم رباعي تجريبي جديد','sh1','2026-01-05','t','t')")
            db.execute("INSERT INTO employee_code_registry VALUES('100','e','t')")
            db.execute("INSERT INTO employee_history(id,employee_id,effective_date,employee_code,full_name,rank,shift_id,changed_by_name,created_at) VALUES('h','e','2026-01-05','099','اسم رباعي تجريبي جديد','جندي','sh1','النظام','t')")
            v2=SRC.split('if (oldVersion < 2)',1)[1].split('if (oldVersion < 3)',1)[0]
            v3=SRC.split('if (oldVersion < 3)',1)[1].split('if (oldVersion < 4)',1)[0]
            for part in (v2,v3):
                for triple,quoted in re.findall(r'db\.execSQL\((?:"""(.*?)"""|"(.*?)")\)',part,re.S): db.execute(triple or quoted)
            db.commit(); migrate(db)
            with db: apply_v5(db); db.execute('PRAGMA user_version=5')
            self.assertEqual(db.execute('PRAGMA user_version').fetchone(),(5,))
            self.assertEqual(db.execute("SELECT employee_id FROM employee_code_registry WHERE employee_code='099'").fetchone(),('e',))
            self.assertEqual(db.execute("SELECT shift_name_snapshot FROM employee_history WHERE id='h'").fetchone(),('قديم',))
            self.assertEqual(db.execute('PRAGMA foreign_key_check').fetchall(),[])
        finally: db.close()
    def test_v5_backup_table_order_and_import_round_trip(self):
        with self.db:
            self.db.execute("INSERT INTO import_runs VALUES('r','actor','t',1,1,0)")
            self.db.execute("INSERT INTO import_row_results VALUES('r',2,'imported','emp1','ok')")
        tables=['system_meta','shifts','statuses','status_definition_history','employees','employee_code_registry','employee_history','users','leave_permission_grants','leave_permission_members','daily_attendance','audit_logs','import_runs','import_row_results']
        snapshot={t:self.db.execute(f'SELECT * FROM {t}').fetchall() for t in tables}
        # SQL-level restore only; Android encryption/auth/backup JSON path still needs a device.
        restored=sqlite3.connect(':memory:'); restored.execute('PRAGMA foreign_keys=ON'); restored.execute('PRAGMA recursive_triggers=ON')
        try:
            create_schema(restored); install_rules(restored); apply_v5(restored)
            with restored:
                restored.execute("INSERT INTO system_meta VALUES('integrity_restore_mode','1')")
                for table, rows in snapshot.items():
                    for row in rows:
                        restored.execute(f'INSERT INTO {table} VALUES ({",".join("?" for _ in row)})',row)
                restored.execute("DELETE FROM system_meta WHERE meta_key='integrity_restore_mode'")
            self.assertEqual(restored.execute('SELECT * FROM import_row_results').fetchall(),snapshot['import_row_results'])
            self.assertEqual(restored.execute('SELECT * FROM employee_code_registry').fetchall(),snapshot['employee_code_registry'])
            self.assertEqual(restored.execute('PRAGMA foreign_key_check').fetchall(),[])
        finally: restored.close()
    def test_legacy_unchanged(self):
        self.assertEqual(self.db.execute("SELECT employee_code,created_at FROM employees WHERE id='emp1'").fetchone(),('100','t'))
        self.assertEqual(self.db.execute('SELECT transaction_id FROM audit_logs').fetchone(),(None,))
    def test_failed_import_rolls_back(self):
        with self.assertRaises(sqlite3.IntegrityError):
            with self.db:
                self.db.execute("INSERT INTO import_runs VALUES('r','actor','t',1,1,0)")
                self.db.execute("INSERT INTO import_row_results VALUES('r',2,'imported','missing','bad')")
        self.assertEqual(self.db.execute('SELECT COUNT(*) FROM import_runs').fetchone()[0],0)

if __name__=='__main__': unittest.main()
