"""Host SQLite invariants and source wiring for I16–I30; not Android UI execution."""
import sqlite3, unittest
from verify_section_b import create_schema, insert_seed, install_rules, ROOT
from verify_f_close import apply_v5
from verify_section_g import install_v6
P=ROOT/'app/src/main/java/com/altamam/app'
class MandatorySecondHost(unittest.TestCase):
    def setUp(self):
        self.db=sqlite3.connect(':memory:'); self.db.execute('PRAGMA foreign_keys=ON')
        create_schema(self.db); insert_seed(self.db); install_rules(self.db); apply_v5(self.db); install_v6(self.db)
        self.db.commit()
    def tearDown(self): self.db.close()
    def test_T16_T17_frozen_snapshot_after_transfer_rename_and_join(self):
        d=self.db
        with d:
            d.execute("INSERT INTO employees(id,employee_code,rank,full_name,shift_id,joined_date,created_at,updated_at) VALUES('emp3','300','جندي','فرد اسم رباعي ثالث','sh1','2026-01-05','t','t')")
            d.execute("INSERT INTO leave_permission_grants(id,grant_type,scope_type,source_shift_id,source_shift_name_snapshot,start_date,end_date,created_at) VALUES('group','leave','shift_group','sh1','الأول','2026-11-01','2026-11-05','t')")
            d.executemany("INSERT INTO leave_permission_members VALUES('group',?)",[(x,) for x in ('emp1','emp2','emp3')])
            d.execute("UPDATE leave_permission_grants SET is_frozen=1 WHERE id='group'")
            d.execute("UPDATE employees SET shift_id='sh2' WHERE id='emp2'")
            d.execute("UPDATE shifts SET name='الاسم الجديد' WHERE id='sh1'")
            d.execute("INSERT INTO employees(id,employee_code,rank,full_name,shift_id,joined_date,created_at,updated_at) VALUES('emp4','400','جندي','فرد اسم رباعي رابع','sh1','2026-11-03','t','t')")
        self.assertEqual(d.execute("SELECT employee_id FROM leave_permission_members WHERE grant_id='group' ORDER BY employee_id").fetchall(), [('emp1',),('emp2',),('emp3',)])
        self.assertEqual(d.execute("SELECT source_shift_name_snapshot FROM leave_permission_grants WHERE id='group'").fetchone(),('الأول',))
        with self.assertRaises(sqlite3.IntegrityError): d.execute("INSERT INTO leave_permission_members VALUES('group','emp4')")
    def test_T26_audit_immutable_and_atomic(self):
        d=self.db
        before=d.execute('SELECT * FROM audit_logs').fetchall()
        with self.assertRaises(sqlite3.IntegrityError):
            with d:
                d.execute("INSERT INTO audit_logs(action_name,actor_name,target_display,created_at,transaction_id,before_details,after_details) VALUES('تعديل','DEMO','emp1','2026-11-03 00:00:00+03:00','tx','قديم','جديد')")
                d.execute("DELETE FROM audit_logs WHERE transaction_id='tx'")
        self.assertEqual(d.execute('SELECT * FROM audit_logs').fetchall(),before)
    def test_T30_failed_import_reverts_people_evidence_and_audit(self):
        d=self.db
        tables=('employees','employee_code_registry','employee_history','import_runs','import_row_results','audit_logs')
        def snapshot(): return {t:d.execute(f'SELECT * FROM {t} ORDER BY rowid').fetchall() for t in tables}
        before=snapshot()
        with self.assertRaises(sqlite3.IntegrityError):
            with d:
                d.execute("INSERT INTO import_runs VALUES('run','DEMO','2026-11-03 00:00:00+03:00',2,2,0)")
                d.execute("INSERT INTO employees(id,employee_code,rank,full_name,shift_id,joined_date,created_at,updated_at) VALUES('new','300','جندي','فرد اسم رباعي ثالث','sh1','2026-11-03','t','t')")
                d.execute("INSERT INTO import_row_results VALUES('run',2,'imported','new','مستورد')")
                d.execute("INSERT INTO audit_logs(action_name,actor_name,target_display,created_at,transaction_id) VALUES('استيراد','DEMO','new','t','run')")
                d.execute("INSERT INTO employees(id,employee_code,rank,full_name,shift_id,joined_date,created_at,updated_at) VALUES('bad','100','جندي','فرد اسم رباعي رابع','sh1','2026-11-03','t','t')")
        self.assertEqual(snapshot(),before)
    def test_T22_T29_future_day_distinct_shared_symbol(self):
        for file in ['ui/MonthlyRosterFragment.kt','ui/CalendarAnalyticsActivity.kt','util/ExcelHelper.kt']:
            self.assertIn('.daySymbol(', (P/file).read_text(), file)
        self.assertIn('futureUnrecordedDays =', (P/'data/AlTamamRepository.kt').read_text())
    def test_T30_import_failure_does_not_display_raw_sql_error(self):
        s=(P/'ui/ExcelImportActivity.kt').read_text()
        self.assertIn('e is DomainException',s)
        self.assertNotIn('setMessage(e.message ?: "تعذر حفظ الصفوف',s)
if __name__=='__main__': unittest.main()
