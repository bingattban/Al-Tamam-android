"""Static regression contracts (not Android runtime tests)."""
import unittest
from pathlib import Path
from contextlib import closing
R=(Path(__file__).resolve().parents[1]/'app/src/main/java/com/altamam/app/data/AlTamamRepository.kt').read_text()
class TransactionSecurity(unittest.TestCase):
    def test_all_explicit_protected_transactions_recheck_session(self):
        for name in ('approveDailyStatus','applyPastCorrection','addEmployee','updateEmployee','removeEmployeesFromForce','addCustomStatus','updateCustomStatus','archiveOrDeleteCustomStatus','renameShift','commitExcelImport','createEncryptedBackup','restoreEncryptedBackup'):
            body=R.split('    override fun '+name+'(',1)[1].split('\n    override fun ',1)[0]
            self.assertRegex(body, r'beginAuditedTransaction\(db(?:, importRunId)?\)\n        try \{\n            verifyTransactionActor\(db, actor\)',name)
    def test_guard_checks_session_and_database(self):
        guard=R.split('private fun verifyTransactionActor(',1)[1].split('private inline fun',1)[0]
        for predicate in ('sessionManager.matches(actor)','isTransactionActorAuthorized(db, actor)'):
            self.assertIn(predicate,guard)
        query=(Path(__file__).resolve().parents[1]/'app/src/main/java/com/altamam/app/data/local/AccountReadQueries.kt').read_text()
        for predicate in ('u.is_active=1','u.auth_version=?','u.role=?',"e.is_active=1"):
            self.assertIn(predicate,query)
    def test_add_shift_and_audit_are_atomic(self):
        body=R.split('fun addShift(',1)[1].split('fun renameShift(',1)[0]
        self.assertLess(body.index('authenticatedWrite(db, actor)'),body.index('db.insertOrThrow'))
        self.assertLess(body.index('db.insertOrThrow'),body.index('insertAuditLog'))
    def test_shift_lookup_matches_previous_full_list(self):
        import sqlite3
        import re
        source=(Path(__file__).resolve().parents[1]/'app/src/main/java/com/altamam/app/data/local/RepositoryReadQueries.kt').read_text()
        previous,current = [re.search(r'"""(.*?)"""',source.split('internal fun '+name+'(',1)[1],re.S).group(1) for name in ('getAllShiftsInternal','getShiftByIdInternal')]
        with closing(sqlite3.connect(':memory:')) as db, db:
            db.executescript("CREATE TABLE shifts(id TEXT PRIMARY KEY,name TEXT,is_default_unassigned INTEGER); CREATE TABLE employees(shift_id TEXT,is_active INTEGER); INSERT INTO shifts VALUES ('a','A',0),('b','B',0),('u','Unassigned',1); INSERT INTO employees VALUES ('a',1),('a',0),('u',1);")
            rows={row[0]:row for row in db.execute(previous)}
            for shift_id in ('a','b','u','missing',"a' OR 1=1 --"):
                self.assertEqual(db.execute(current,(shift_id,)).fetchone(),rows.get(shift_id))
    def test_shift_validation_and_readback_are_inside_transaction(self):
        body=R.split('fun addShift(',1)[1].split('fun renameShift(',1)[0]
        tokens=('authenticatedWrite(db, actor)','SELECT 1 FROM shifts WHERE name','db.insertOrThrow','insertAuditLog','getShiftByIdInternal','verifyTransactionActor(db, actor)')
        self.assertEqual([body.index(t) for t in tokens], sorted(body.index(t) for t in tokens))
    def test_backup_encryption_precedes_audit(self):
        body=R.split('fun createEncryptedBackup(',1)[1].split('private fun replaceBackupPayload(',1)[0]
        self.assertLess(body.index('val encrypted = encodeBackup('),body.index('insertAuditLog'))
        encoder=(Path(__file__).resolve().parents[1]/'app/src/main/java/com/altamam/app/data/local/BackupPayloadQueries.kt').read_text().split('internal fun encodeBackup(',1)[1].split('internal fun inspectEncryptedBackup(',1)[0]
        self.assertIn('return SecurityUtils.encryptBackup(',encoder)
    def test_approval_revalidates_date_employee_and_status(self):
        body=R.split('fun approveDailyStatus(',1)[1].split('fun getEmployeeAttendanceInRange(',1)[0]
        for predicate in ('start != commitToday','!latest.isActive || latest.version != emp.version','commitStatus.isArchived || commitStatus.isSmartPending'):
            self.assertIn(predicate,body)
    def test_correction_requires_confirmed_signature(self):
        body=R.split('fun applyPastCorrection(',1)[1].split('fun listActiveEmployees(',1)[0]
        self.assertIn('expectedPreviewSignature: String',body)
        self.assertIn('expectedPreviewSignature.isBlank() || impact.preview.signature != expectedPreviewSignature',body)
    def test_import_provenance_and_shift_revalidation(self):
        body=R.split('fun commitExcelImport(',1)[1].split('fun listEmployeesForReporting(',1)[0]
        self.assertIn('val importRunId = UUID.randomUUID()',body)
        self.assertIn('currentMatch?.id ?: AlTamamDbHelper.SHIFT_UNASSIGNED_ID',body)
        self.assertIn('for (row in preview.rejectedRows)',body)
        self.assertEqual(body.count('"نتيجة صف استيراد Excel"'),2)
        self.assertLess(body.index('val importRunId'),body.index('db.setTransactionSuccessful()'))
    def test_master_data_validation_and_final_actor_check_inside_transaction(self):
        for name in ('addCustomStatus','updateCustomStatus','archiveOrDeleteCustomStatus','renameShift'):
            with self.subTest(name=name):
                body=R.split('    override fun '+name+'(',1)[1].split('\n    override fun ',1)[0]
                begin=body.index('beginAuditedTransaction(db)')
                first=body.index('verifyTransactionActor(db, actor)')
                last=body.rindex('verifyTransactionActor(db, actor)')
                commit=body.index('db.setTransactionSuccessful()')
                self.assertLess(begin,first)
                self.assertLess(body.rindex('insertAuditLog'),last)
                self.assertLess(last,commit)
                self.assertLess(commit,body.index('endAuditedTransaction(db)'))
                for token in ('val dup =','val st =','val existing =','val now ='):
                    if token in body:
                        self.assertLess(first,body.index(token))
                if name != 'archiveOrDeleteCustomStatus':
                    self.assertIn('val effectiveDate = now.substring(0, 10)',body)
                    self.assertLess(last,body.index('DateUtils.todayStr() != effectiveDate'))
        created=R.split('override fun addCustomStatus(',1)[1].split('override fun updateCustomStatus(',1)[0]
        self.assertLess(created.index('val created = getStatusByIdInternal'),created.index('db.setTransactionSuccessful()'))
    def test_master_data_updates_require_exactly_one_row(self):
        import re
        for name,count in [('updateCustomStatus',1),('archiveOrDeleteCustomStatus',1),('renameShift',2)]:
            body=R.split('override fun '+name+'(',1)[1].split('override fun ',1)[0]
            self.assertEqual(body.count('db.update('),count)
            self.assertEqual(body.count('if (db.update('),count)
            self.assertEqual(len(re.findall(r'\) != 1\)\s*throw DomainException',body)),count)
    def test_rename_shift_failed_second_member_rolls_back_everything(self):
        import sqlite3, re
        body=R.split('override fun renameShift(',1)[1].split('override fun ',1)[0]
        predicate=re.search(r'"(id = \? AND version = \? AND is_active = 1)"',body).group(1)
        with closing(sqlite3.connect(':memory:')) as db:
            db.executescript("""CREATE TABLE employees(id TEXT PRIMARY KEY,version INTEGER,is_active INTEGER);
                CREATE TABLE shifts(id TEXT PRIMARY KEY,name TEXT);
                CREATE TABLE history(employee_id TEXT,shift_name TEXT);
                CREATE TABLE audit(action TEXT);
                INSERT INTO employees VALUES('a',2,1),('b',3,1);
                INSERT INTO shifts VALUES('s','old');
                CREATE TRIGGER ignore_second BEFORE UPDATE ON employees WHEN OLD.id='b' BEGIN SELECT RAISE(IGNORE); END;""")
            def rename():
                with db:
                    for employee,version in [('a',2),('b',3)]:
                        if db.execute('UPDATE employees SET version=version+1 WHERE '+predicate,(employee,version)).rowcount != 1:
                            raise ValueError('update rejected')
                        db.execute('INSERT INTO history VALUES(?,?)',(employee,'new'))
                    if db.execute("UPDATE shifts SET name='new' WHERE id='s'").rowcount != 1:
                        raise ValueError('shift rejected')
                    db.execute("INSERT INTO audit VALUES('renamed')")
            with self.assertRaises(ValueError): rename()
            self.assertEqual(db.execute('SELECT * FROM employees ORDER BY id').fetchall(),[('a',2,1),('b',3,1)])
            self.assertEqual(db.execute('SELECT name FROM shifts').fetchone(),('old',))
            self.assertEqual(db.execute('SELECT * FROM history').fetchall(),[])
            self.assertEqual(db.execute('SELECT * FROM audit').fetchall(),[])
            db.execute('DROP TRIGGER ignore_second')
            rename()
            self.assertEqual(db.execute('SELECT version FROM employees ORDER BY id').fetchall(),[(3,),(4,)])
            self.assertEqual(db.execute('SELECT name FROM shifts').fetchone(),('new',))
            self.assertEqual(db.execute('SELECT COUNT(*) FROM history').fetchone(),(2,))
            self.assertEqual(db.execute('SELECT COUNT(*) FROM audit').fetchone(),(1,))
    def test_status_ignored_update_cannot_create_history_or_audit(self):
        import sqlite3
        with closing(sqlite3.connect(':memory:')) as db:
            db.executescript("""CREATE TABLE statuses(id TEXT PRIMARY KEY,name TEXT,is_archived INTEGER);
                CREATE TABLE history(name TEXT); CREATE TABLE audit(action TEXT);
                INSERT INTO statuses VALUES('s','old',0);
                CREATE TRIGGER ignore_status BEFORE UPDATE ON statuses BEGIN SELECT RAISE(IGNORE); END;""")
            for update in ("UPDATE statuses SET name='new' WHERE id='s'", "UPDATE statuses SET is_archived=1 WHERE id='s'"):
                with self.assertRaises(ValueError):
                    with db:
                        if db.execute(update).rowcount != 1: raise ValueError('update rejected')
                        db.execute("INSERT INTO history VALUES('new')")
                        db.execute("INSERT INTO audit VALUES('success')")
                self.assertEqual(db.execute('SELECT * FROM statuses').fetchall(),[('s','old',0)])
                self.assertEqual(db.execute('SELECT * FROM history').fetchall(),[])
                self.assertEqual(db.execute('SELECT * FROM audit').fetchall(),[])
if __name__=='__main__': unittest.main()
