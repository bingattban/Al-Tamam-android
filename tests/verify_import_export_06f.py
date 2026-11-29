"""Static transaction wiring checks; actual Android concurrency remains a device gate."""
import unittest
from pathlib import Path
R=(Path(__file__).resolve().parents[1]/'app/src/main/java/com/altamam/app/data/AlTamamRepository.kt').read_text()
C=R.split('override fun commitExcelImport(',1)[1].split('override fun listEmployeesForReporting(',1)[0]
class ImportExport06F(unittest.TestCase):
    def test_timestamp_inside_transaction(self):
        self.assertLess(C.index('beginAuditedTransaction'),C.index('val now = DateUtils.nowEventTimestamp()'))
        self.assertIn('val todayStr = now.substring(0, 10)',C)
    def test_final_session_and_date(self):
        self.assertLess(C.rindex('insertAuditLog('),C.rindex('verifyTransactionActor(db, actor)'))
        self.assertLess(C.rindex('verifyTransactionActor(db, actor)'),C.index('if (DateUtils.todayStr() != todayStr)'))
        self.assertLess(C.index('if (DateUtils.todayStr() != todayStr)'),C.index('db.setTransactionSuccessful()'))
    def test_commit_preview_bounds_and_trim(self):
        self.assertIn('allRows.size > 20_000',C)
        self.assertIn('it.excelRowNumber !in 1..1_048_576',C)
        self.assertIn('any { it != it.trim() }',C)
    def test_report_list_session_snapshot(self):
        body=R.split('override fun listEmployeesForReporting(',1)[1].split('override fun generateReports(',1)[0]
        self.assertEqual(body.count('verifyTransactionActor(db, actor)'),2)
        self.assertLess(body.index('db.beginTransaction()'),body.index('readEmployeesForReporting(db,'))
        self.assertIn('finally { db.endTransaction() }',body)
