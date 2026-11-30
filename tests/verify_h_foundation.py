"""Regression checks for H00-H03; Android repository integration lives in androidTest."""
from pathlib import Path
import unittest
from verify_section_c import schema, triggers, user
import sqlite3
ROOT=Path(__file__).resolve().parents[1]
R=(ROOT/'app/src/main/java/com/altamam/app/data/AlTamamRepository.kt').read_text()
S=(ROOT/'app/src/main/java/com/altamam/app/security/SecurityUtils.kt').read_text()
class FoundationH(unittest.TestCase):
    def test_shift_snapshot_resolved_inside_write(self):
        for method,local in [('addEmployee','shift'),('updateEmployee','newShift')]:
            body=R.split('override fun '+method+'(',1)[1].split('override fun ',1)[0]
            self.assertIn('val '+local+' = getShiftByIdInternal',body.split('verifyTransactionActor(db, actor)',1)[1])
            self.assertNotIn('val '+local+' = getShiftByIdInternal',body.split('beginAuditedTransaction(db)',1)[0])
    def test_invalid_supervisor_read_does_not_mutate(self):
        self.assertNotIn('disableUserInternal',R)
        self.assertIn('sessionManager.clearIfBinding(binding)',R.split('override fun requireActiveSession()',1)[1].split('private fun localBootstrapPermitted',1)[0])
    def test_rename_does_not_create_pre_join_history(self):
        body=R.split('override fun renameShift(',1)[1].split('override fun previewExcelImport(',1)[0]
        self.assertIn('maxOf(effectiveDate, emp.joinedDate)',body)
        self.assertIn('put("version", emp.version + 1)',body)
    def test_isolated_preferences_for_android_repository_test(self):
        self.assertIn('preferencesName: String = "altamam_session_prefs"',S)
        self.assertIn('getSharedPreferences(preferencesName',S)
    def test_revoke_supervisor_and_preserve_employee_on_rollback(self):
        db=sqlite3.connect(':memory:')
        try:
            db.execute('PRAGMA foreign_keys=ON');db.execute('PRAGMA recursive_triggers=ON');schema(db)
            db.execute("INSERT INTO shifts(id,name,created_at,updated_at) VALUES('sh','DEMO','t','t')")
            db.execute("INSERT INTO employees(id,employee_code,rank,full_name,shift_id,joined_date,created_at,updated_at) VALUES('e','D1','جندي','اسم رباعي تجريبي فرد','sh','2026-01-01','t','t')")
            triggers(db);user(db,'sup','demox','supervisor',emp='e');db.commit()
            db.execute('BEGIN');db.execute("UPDATE employees SET is_active=0,removed_date='2026-02-01' WHERE id='e'")
            self.assertEqual(db.execute("SELECT is_active,auth_version FROM users WHERE id='sup'").fetchone(),(0,1));db.rollback()
            self.assertEqual(db.execute("SELECT is_active,auth_version FROM users WHERE id='sup'").fetchone(),(1,0))
            self.assertEqual(db.execute("SELECT is_active FROM employees WHERE id='e'").fetchone(),(1,))
        finally: db.close()
    def test_prior_month_identity_and_shift_snapshot_survive_rename(self):
        db=sqlite3.connect(':memory:')
        try:
            db.execute('PRAGMA foreign_keys=ON');db.execute('PRAGMA recursive_triggers=ON');schema(db)
            db.execute("INSERT INTO shifts(id,name,created_at,updated_at) VALUES('old','قديم','t','t'),('new','جديد','t','t')")
            db.execute("INSERT INTO employees(id,employee_code,rank,full_name,shift_id,joined_date,created_at,updated_at) VALUES('e','D1','جندي','اسم رباعي تجريبي فرد','old','2026-01-01','t','t')")
            db.execute("INSERT INTO employee_code_registry VALUES('D1','e','t')")
            triggers(db)
            insert="INSERT INTO employee_history(id,employee_id,effective_date,employee_code,full_name,rank,shift_id,shift_name_snapshot,changed_by_name,created_at) VALUES(?,?,?,?,?,?,?,?,?,?)"
            db.execute(insert,('h1','e','2026-01-01','D1','اسم رباعي تجريبي فرد','جندي','old','قديم','DEMO','t'))
            db.execute("INSERT INTO employee_code_registry VALUES('D2','e','t')")
            db.execute("UPDATE employees SET employee_code='D2',rank='رقيب',shift_id='new',version=version+1 WHERE id='e'")
            db.execute(insert,('h2','e','2026-02-01','D2','اسم رباعي تجريبي فرد','رقيب','new','جديد','DEMO','t'))
            db.execute("UPDATE shifts SET name='معدل' WHERE id='new'")
            db.execute(insert,('h3','e','2026-02-02','D2','اسم رباعي تجريبي فرد','رقيب','new','معدل','DEMO','t'))
            q="SELECT employee_code,rank,shift_id,shift_name_snapshot FROM employee_history WHERE employee_id='e' AND effective_date<=? ORDER BY effective_date DESC,created_at DESC,rowid DESC LIMIT 1"
            self.assertEqual(db.execute(q,('2026-01-31',)).fetchone(),('D1','جندي','old','قديم'))
            self.assertEqual(db.execute(q,('2026-02-01',)).fetchone(),('D2','رقيب','new','جديد'))
            self.assertEqual(db.execute(q,('2026-02-02',)).fetchone(),('D2','رقيب','new','معدل'))
            with self.assertRaises(sqlite3.IntegrityError): db.execute("UPDATE employee_history SET shift_name_snapshot='خطأ' WHERE id='h1'")
        finally: db.close()
