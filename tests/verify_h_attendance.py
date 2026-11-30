"""Source-level guards for the H04-H07 repository boundaries (not device tests)."""
from pathlib import Path
import unittest
ROOT=Path(__file__).resolve().parents[1]
R=(ROOT/'app/src/main/java/com/altamam/app/data/AlTamamRepository.kt').read_text()
class HAttendance(unittest.TestCase):
    def test_approval_does_not_silently_skip_pre_join_days(self):
        body=R.split('override fun approveDailyStatus(',1)[1].split('override fun getEmployeeAttendanceInRange(',1)[0]
        self.assertNotIn('if (dStr < emp.joinedDate) continue',body)
        self.assertIn('validateApprovalMembership',body.split('verifyTransactionActor(db, actor)',1)[1])
    def test_preview_checks_membership(self):
        body=R.split('override fun previewDailyApproval(',1)[1].split('private fun dailyApprovalSignature(',1)[0]
        self.assertIn('validateApprovalMembership',body)
    def test_standalone_correction_does_not_create_or_overwrite_grants(self):
        body=(ROOT/'app/src/main/java/com/altamam/app/data/local/AttendanceCorrectionPlanner.kt').read_text().split('internal fun preparedCorrection(',1)[1].split('internal fun correctionImpactPlan(',1)[0]
        self.assertNotIn('status.id == AlTamamDbHelper.STATUS_LEAVE_ID',body)
        self.assertIn('findGrantCovering(db, emp.id, d) != null',body)
        self.assertIn('if (exceptionalClosedMonthOverride) "exceptional_correction" else "correction"',R)
    def test_import_rejects_all_duplicate_codes(self):
        body=(Path(__file__).resolve().parents[1]/'app/src/main/java/com/altamam/app/util/EmployeeImportPlanner.kt').read_text()
        self.assertIn('codeCounts',body)
        self.assertIn('(codeCounts[code] ?: 0) > 1',body)
    def test_monthly_sort_uses_historical_code(self):
        body=R.split('override fun getMonthlyRoster(',1)[1].split('override fun previewDailyApprovalConflicts(',1)[0]
        self.assertIn('candidates.sortedWith',body)
        self.assertIn('it.snapshot.employeeCode',body.split('candidates.sortedWith',1)[1])
