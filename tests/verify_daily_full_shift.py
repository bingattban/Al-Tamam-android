import unittest
from pathlib import Path
P = Path(__file__).resolve().parents[1] / 'app/src/main/java/com/altamam/app'
UI = (P/'ui/DailyAttendanceActivity.kt').read_text()
VM = (P/'ui/state/DailyAttendanceViewModel.kt').read_text()
REPO = (P/'data/AlTamamRepository.kt').read_text()
class FullShift(unittest.TestCase):
    def test_selector_uses_registered_shifts_not_search(self):
        self.assertIn('تحديد شفت كامل', UI)
        self.assertNotIn('تحديد الظاهرين', UI)
        self.assertIn('shifts.forEach { shift ->', UI)
        self.assertIn('model.selectFullShift(shift.id)', UI)
        self.assertIn('s.allEmployees.filter { it.isActive && it.shiftId == id }', VM)
    def test_membership_checked_in_both_transactions(self):
        preview = REPO.split('override fun previewDailyApproval(',1)[1].split('private fun validateApprovalMembership',1)[0]
        commit = REPO.split('override fun approveDailyStatus(',1)[1].split('override fun ',1)[0]
        signature = REPO.split('private fun dailyApprovalSignature(',1)[1].split('override fun approveDailyStatus(',1)[0]
        self.assertLess(preview.index('db.beginTransaction()'),preview.index('dailyApprovalSignature('))
        self.assertLess(commit.index('beginAuditedTransaction(db)'),commit.index('dailyApprovalSignature('))
        self.assertLess(commit.index('dailyApprovalSignature('),commit.index('upsertDailyAttendanceRow('))
        self.assertIn('val selectedShift = fullShiftId ?: scope',signature)
        self.assertIn('if (actual != employeeIds.toSet()) throw DomainException',signature)
        self.assertIn('reason.trim(), scope, fullShiftId',signature)
        self.assertIn('scope != null && fullShiftId != null',signature)
    def test_group_leave_semantics_unchanged(self):
        self.assertIn('if (isLeave && !leaveScopeShiftId.isNullOrBlank()) "shift_group" else "individual"', REPO)
        self.assertEqual(UI.count('fullShiftId = request.fullShiftId'),2)
