"""Regression contracts for phase 18; SQLite checks and source wiring, not device tests."""
import unittest
import sqlite3
from contextlib import closing
from pathlib import Path
R = (Path(__file__).resolve().parents[1] / 'app/src/main/java/com/altamam/app/data/AlTamamRepository.kt').read_text()
def method(name):
    return R.split('override fun ' + name + '(', 1)[1].split('\n    override fun ', 1)[0]

class ImportAccountTransactions(unittest.TestCase):
    def test_import_uses_transaction_snapshot(self):
        body = method('commitExcelImport')
        self.assertLess(body.index('beginAuditedTransaction'), body.index('readImportLookupSnapshot(db)'))
        self.assertLess(body.index('readImportLookupSnapshot(db)'), body.index('for (row in preview.validNewRows)'))
        self.assertIn('!knownCodes.add(row.employeeCode)', body)
        self.assertIn('!knownNames.add(row.fullName)', body)
        self.assertIn('!row.duplicateNameWarning && newNameCollision', body)
        self.assertIn('shiftsById[targetShiftId]?.name', body)
        self.assertNotIn('db.rawQuery(', body)
        self.assertNotIn('getShiftByIdInternal(', body)
        self.assertLess(body.index('for (row in preview.rejectedRows)'), body.index('db.setTransactionSuccessful()'))
    def test_user_mutations_check_affected_rows_before_audit(self):
        for name in ('changeOwnPassword','updateUser','setUserActive','resetUserPassword','deleteUser'):
            body = method(name)
            self.assertIn('!= 1) throw DomainException', body.replace('!= 1)\n                throw','!= 1) throw'))
            self.assertLess(body.index('!= 1)'), body.index('insertAuditLog('))
    def test_account_and_audit_recheck_after_write(self):
        for name in ('createUser','updateUser','setUserActive','resetUserPassword','deleteUser','deleteAuditLog'):
            body=method(name)
            self.assertGreater(body.rindex('verifyTransactionActor(db, actor)'),body.index('insertAuditLog('),name)
        body=method('changeOwnPassword')
        self.assertGreater(body.index('sessionManager.matches(actor)'),body.index('insertAuditLog('))
    def test_account_readback_failure_is_domain_error(self):
        for name in ('createUser','updateUser'):
            body=method(name)
            self.assertIn('val saved = getUserByIdInternal',body)
            self.assertIn('?: throw DomainException("تعذر إعادة قراءة الحساب',body)
            self.assertLess(body.index('val saved ='),body.rindex('verifyTransactionActor'))
    def test_sqlite_import_conflict_rolls_back_batch(self):
        with closing(sqlite3.connect(':memory:')) as db:
            db.executescript('CREATE TABLE employees(code TEXT UNIQUE,name TEXT); CREATE TABLE runs(id TEXT PRIMARY KEY); CREATE TABLE audit(msg TEXT); INSERT INTO employees VALUES (\'old\',\'existing\');')
            with self.assertRaises(sqlite3.IntegrityError):
                with db:
                    db.execute("INSERT INTO runs VALUES ('batch')")
                    db.execute("INSERT INTO employees VALUES ('new','first')")
                    db.execute("INSERT INTO audit VALUES ('imported first')")
                    db.execute("INSERT INTO employees VALUES ('old','second')")
            self.assertEqual(db.execute('SELECT * FROM employees').fetchall(), [('old','existing')])
            self.assertEqual(db.execute('SELECT * FROM runs').fetchall(), [])
            self.assertEqual(db.execute('SELECT * FROM audit').fetchall(), [])
if __name__ == '__main__': unittest.main()
