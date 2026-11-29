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
if __name__=='__main__': unittest.main()
