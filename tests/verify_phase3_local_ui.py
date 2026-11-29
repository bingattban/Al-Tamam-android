"""Source regression checks; actual rendering requires Android instrumentation."""
import unittest
from pathlib import Path
P = Path(__file__).resolve().parents[1] / 'app/src/main/java/com/altamam/app/ui'
class LocalUiPhase3(unittest.TestCase):
    def test_monthly_navigation(self):
        s = (P/'MonthlyRosterFragment.kt').read_text()
        for token in ('MonthlyScrollPolicy.todayOffset(todayColumn', 'animateScrollTo(0)', 'todayOffset.coerceAtMost(horizontal.maxValue)', 'animateScrollTo(horizontal.maxValue)', 'loaded && currentRows.isNotEmpty() && todayColumn > 0', 'SecureFlagPolicy.SecureOn', 'دليل الرموز'):
            self.assertIn(token, s)
    def test_daily_rows_and_selection(self):
        s = (P/'DailyAttendanceActivity.kt').read_text()
        for token in ('index % 2 != 0 -> ext.tableStripe', 'rosterRowMinHeight', 'model.selectEmployee(emp.id, chosen)', 'remember(allEmployees, scopeShift)', 'expectedPreviewSignature = signature'):
            self.assertIn(token, s)
    def test_management_routes_still_guarded(self):
        s = (P/'ManagementFragment.kt').read_text()
        self.assertIn('repository.requireActiveSession()', s)
        self.assertIn('item.adminOnly && current.role != UserRole.ADMIN && current.role != UserRole.SUPER_ADMIN', s)
        self.assertIn('معاينة وتصدير التقارير العربية', s)
if __name__ == '__main__': unittest.main()
