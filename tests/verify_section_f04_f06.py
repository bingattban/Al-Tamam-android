"""Execute the actual schema and v4 migration SQL using file-backed SQLite.
Android SQLiteOpenHelper lifecycle and on-device UI remain separate acceptance gates.
"""
import re, sqlite3, tempfile, unittest
from pathlib import Path
from verify_section_b import create_schema, insert_seed, install_rules, SRC, ROOT

REPO=(ROOT/'app/src/main/java/com/altamam/app/data/AlTamamRepository.kt').read_text()
CONTRACT=(ROOT/'app/src/main/java/com/altamam/app/data/AlTamamRepositoryContract.kt').read_text()
MIGRATION=SRC.split('private fun reconcileAdministrativeNumbers(',1)[1].split('/** System statuses',1)[0]
CHECK=re.search(r'rawQuery\("""(.*?)"""',MIGRATION,re.S).group(1)
BACKFILL=re.findall(r'db.execSQL\("""(.*?)"""',MIGRATION,re.S)

def migrate(db):
    with db:
        if db.execute(CHECK).fetchone(): raise sqlite3.IntegrityError('ownership conflict')
        for sql in BACKFILL: db.execute(sql)
        install_rules(db)
        db.execute('PRAGMA user_version=4')

def employee(db,eid,code,name='اسم رباعي تجريبي جديد'):
    db.execute('''INSERT INTO employees(id,employee_code,rank,full_name,shift_id,joined_date,created_at,updated_at)
        VALUES(?,?,'جندي',?,'sh1','2026-01-05','t','t')''',(eid,code,name))

def history(db,hid,eid,code,date='2026-01-08'):
    db.execute('''INSERT INTO employee_history(id,employee_id,effective_date,employee_code,full_name,rank,shift_id,changed_by_name,created_at)
        VALUES(?,?,?,?,'اسم رباعي تجريبي جديد','جندي','sh1','اختبار','t')''',(hid,eid,date,code))

class Foundation(unittest.TestCase):
    def setUp(self):
        self.tmp=tempfile.TemporaryDirectory(); self.path=Path(self.tmp.name)/'DEMO.sqlite'
        self.db=sqlite3.connect(self.path); self.db.execute('PRAGMA foreign_keys=ON'); self.db.execute('PRAGMA recursive_triggers=ON')
        create_schema(self.db); insert_seed(self.db); self.db.commit()
    def tearDown(self): self.db.close(); self.tmp.cleanup()
    def test_v3_backfill_missing_current_and_history_numbers(self):
        self.db.execute("DELETE FROM employee_code_registry WHERE employee_code='100'")
        history(self.db,'older','emp1','099'); self.db.commit(); migrate(self.db)
        self.assertEqual(self.db.execute("SELECT employee_id FROM employee_code_registry WHERE employee_code='099'").fetchone(),('emp1',))
        self.assertEqual(self.db.execute("SELECT employee_id FROM employee_code_registry WHERE employee_code='100'").fetchone(),('emp1',))
        self.assertEqual(self.db.execute('PRAGMA user_version').fetchone(),(4,))
    def test_full_v1_to_v4_sql_chain(self):
        old=sqlite3.connect(':memory:'); old.execute('PRAGMA foreign_keys=ON')
        try:
            old.executescript((ROOT/'tests/fixtures/schema_v1.sql').read_text())
            old.execute("INSERT INTO shifts(id,name,created_at,updated_at) VALUES('sh1','قديم','t','t')")
            employee(old,'emp1','100'); old.execute("INSERT INTO employee_code_registry VALUES('100','emp1','t')")
            old.execute("INSERT INTO employee_history(id,employee_id,effective_date,employee_code,full_name,rank,shift_id,changed_by_name,created_at) VALUES('h1','emp1','2026-01-05','099','اسم رباعي تجريبي','جندي','sh1','النظام','t')")
            v2=SRC.split('if (oldVersion < 2)',1)[1].split('if (oldVersion < 3)',1)[0]
            v3=SRC.split('if (oldVersion < 3)',1)[1].split('if (oldVersion < 4)',1)[0]
            for part in (v2,v3):
                for triple,quoted in re.findall(r'db\.execSQL\((?:"""(.*?)"""|"(.*?)")\)',part,re.S): old.execute(triple or quoted)
            old.commit(); migrate(old)
            self.assertEqual(old.execute("SELECT employee_id FROM employee_code_registry WHERE employee_code='099'").fetchone(),('emp1',))
            self.assertEqual(old.execute("SELECT shift_name_snapshot FROM employee_history WHERE id='h1'").fetchone(),('قديم',))
            self.assertIn('auth_version',[r[1] for r in old.execute('PRAGMA table_info(users)')])
            self.assertEqual(old.execute('PRAGMA foreign_key_check').fetchall(),[])
        finally: old.close()
    def test_v4_refuses_history_owner_conflict_on_restore(self):
        migrate(self.db)
        self.db.execute("INSERT INTO system_meta VALUES('integrity_restore_mode','1')")
        history(self.db,'invalid','emp2','100'); self.assertIsNotNone(self.db.execute(CHECK).fetchone())
        self.assertIn('priorReservations',REPO); self.assertIn('if (!stillOwned) throw DomainException',REPO)
        self.assertIn('reconcileAdministrativeNumbers(db)',SRC.split('fun finishPrivilegedRestore',1)[1].split('private fun reconcileAdministrativeNumbers',1)[0])
    def test_conflict_aborts_and_preserves_version(self):
        history(self.db,'conflict','emp2','100'); self.db.execute('PRAGMA user_version=3'); self.db.commit()
        with self.assertRaises(sqlite3.IntegrityError): migrate(self.db)
        self.assertEqual(self.db.execute('PRAGMA user_version').fetchone(),(3,))
        self.assertEqual(self.db.execute("SELECT employee_id FROM employee_code_registry WHERE employee_code='100'").fetchone(),('emp1',))
    def test_insert_registers_and_duplicate_name_not_unique(self):
        migrate(self.db); employee(self.db,'emp3','300'); employee(self.db,'emp4','400'); history(self.db,'h3','emp3','300')
        self.assertEqual(self.db.execute("SELECT employee_id FROM employee_code_registry WHERE employee_code='300'").fetchone(),('emp3',))
        self.assertEqual(self.db.execute("SELECT COUNT(*) FROM employees WHERE full_name='اسم رباعي تجريبي جديد'").fetchone(),(2,))
    def test_old_number_cannot_be_reused_after_change_or_removal(self):
        migrate(self.db); self.db.execute("INSERT INTO employee_code_registry VALUES('101','emp1','t')"); self.db.execute("UPDATE employees SET employee_code='101',version=2 WHERE id='emp1'"); history(self.db,'h2','emp1','101')
        self.db.execute("UPDATE employees SET is_active=0,removed_date='2026-02-01' WHERE id='emp1'")
        with self.assertRaises(sqlite3.IntegrityError): employee(self.db,'emp3','100')
        with self.assertRaises(sqlite3.IntegrityError): history(self.db,'bad','emp2','100')
        with self.assertRaises(sqlite3.IntegrityError): self.db.execute("INSERT OR REPLACE INTO employee_code_registry VALUES('100','emp2','t')")
        self.assertEqual(self.db.execute("SELECT employee_code FROM employee_history WHERE employee_id='emp1' AND effective_date<='2026-01-07' ORDER BY effective_date DESC LIMIT 1").fetchone(),('100',))
    def test_owner_can_reuse_own_number(self):
        migrate(self.db); self.db.execute("INSERT INTO employee_code_registry VALUES('101','emp1','t')"); self.db.execute("UPDATE employees SET employee_code='101' WHERE id='emp1'"); self.db.execute("UPDATE employees SET employee_code='100' WHERE id='emp1'")
        self.assertEqual(self.db.execute("SELECT COUNT(*) FROM employee_code_registry WHERE employee_id='emp1'").fetchone(),(2,))
    def test_failed_insert_rolls_back_auto_registry(self):
        migrate(self.db)
        with self.assertRaises(sqlite3.IntegrityError):
            with self.db:
                employee(self.db,'emp3','300'); history(self.db,'bad','emp3','100')
        self.assertIsNone(self.db.execute("SELECT 1 FROM employees WHERE id='emp3'").fetchone())
        self.assertIsNone(self.db.execute("SELECT 1 FROM employee_code_registry WHERE employee_code='300'").fetchone())
    def test_reopen_preserves_history_daily_and_ownership(self):
        migrate(self.db); employee(self.db,'emp3','300'); history(self.db,'h3','emp3','300'); self.db.execute("INSERT INTO daily_attendance(id,employee_id,attendance_date,status_id,source_type,approved_at) VALUES('a','emp3','2026-01-08','status-present','manual','t')"); self.db.commit(); self.db.close()
        self.db=sqlite3.connect(self.path); self.db.execute('PRAGMA foreign_keys=ON'); self.db.execute('PRAGMA recursive_triggers=ON')
        self.assertEqual(self.db.execute("SELECT employee_code FROM employee_history WHERE id='h3'").fetchone(),('300',)); self.assertEqual(self.db.execute("SELECT employee_id FROM daily_attendance WHERE id='a'").fetchone(),('emp3',)); self.assertEqual(self.db.execute('PRAGMA foreign_key_check').fetchall(),[])
        with self.assertRaises(sqlite3.IntegrityError): employee(self.db,'emp4','300')
    def test_stale_revision_across_two_connections(self):
        migrate(self.db); other=sqlite3.connect(self.path)
        try:
            old=other.execute("SELECT version FROM employees WHERE id='emp1'").fetchone()[0]
            self.db.execute("UPDATE employees SET rank='رقيب',version=version+1 WHERE id='emp1' AND version=?",(old,)); self.db.commit()
            with other:
                n=other.execute("UPDATE employees SET rank='ملازم',version=version+1 WHERE id='emp1' AND version=?",(old,)).rowcount
                self.assertEqual(n,0)
        finally: other.close()
    def test_contract_and_demo_boundary(self):
        self.assertIn(': AlTamamRepositoryContract',REPO); self.assertNotIn('android.database',CONTRACT)
        self.assertIn('duplicateNameConfirmed: Boolean = false',CONTRACT)
        self.assertIn('DEMO_LOCAL_ONLY',SRC); self.assertIn('if (!debugDemo)',SRC); self.assertIn('DEMO-${info.first}',SRC)
        self.assertIn('if (!localBootstrapPermitted())',REPO)
    def test_replace_cannot_bypass_identity_or_reservations(self):
        migrate(self.db)
        with self.assertRaises(sqlite3.IntegrityError): self.db.execute("INSERT OR REPLACE INTO employee_code_registry VALUES('100','emp1','changed')")
        with self.assertRaises(sqlite3.IntegrityError): self.db.execute("INSERT OR REPLACE INTO employees SELECT * FROM employees WHERE id='emp1'")
    def test_foreign_keys_reject_unknown_employee_and_shift(self):
        migrate(self.db)
        with self.assertRaises(sqlite3.IntegrityError): history(self.db,'bad','no-id','100')
        with self.assertRaises(sqlite3.IntegrityError): self.db.execute("UPDATE employees SET shift_id='unknown' WHERE id='emp1'")

if __name__=='__main__': unittest.main(verbosity=2)
