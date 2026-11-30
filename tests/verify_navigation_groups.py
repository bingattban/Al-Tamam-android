import unittest
from pathlib import Path

P = Path(__file__).resolve().parents[1] / 'app/src/main/java/com/altamam/app/ui'
M = (P/'ManagementFragment.kt').read_text()
S = (P/'SettingsFragment.kt').read_text()
MAIN = (P/'MainActivity.kt').read_text()

class NavigationGroups(unittest.TestCase):
    def test_workforce_group(self):
        group = M.split('val workforceItems = listOf(', 1)[1].split('val statusItems', 1)[0]
        routes = ['DailyAttendanceActivity', 'PersonnelActivity', 'CorrectionActivity', 'ReportsActivity']
        self.assertEqual([group.index(r+'::class.java') for r in routes], sorted(group.index(r+'::class.java') for r in routes))
        self.assertEqual(group.count('::class.java'), 4)
        self.assertIn('"إدارة القوة"', M)
    def test_status_group(self):
        group = M.split('val statusItems = listOf(', 1)[1].split('val standaloneItems', 1)[0]
        self.assertEqual(group.count('::class.java'), 3)
        self.assertIn('focusSection = "statuses"', group)
        self.assertIn('focusSection = "shifts"', group)
        self.assertIn('ExcelImportActivity::class.java', group)
        self.assertIn('"الحالات والكشوفات"', M)
    def test_direct_entries_and_calendar(self):
        group = M.split('val standaloneItems = listOf(', 1)[1].split('val root', 1)[0]
        self.assertEqual(group.count('::class.java'), 3)
        self.assertIn('ReminderNotesActivity::class.java, adminOnly = true', group)
        self.assertIn('UsersActivity::class.java, adminOnly = true', group)
        self.assertIn('AuditLogActivity::class.java', group)
        self.assertNotIn('CalendarAnalyticsActivity::class.java', M)
        self.assertIn('Intent(this, CalendarAnalyticsActivity::class.java)', MAIN)
    def test_backup_in_settings_with_live_role_check(self):
        self.assertNotIn('BackupActivity::class.java', M)
        self.assertIn('if (user?.role == UserRole.SUPER_ADMIN || user?.role == UserRole.ADMIN)', S)
        block = S.split('if (user?.role == UserRole.SUPER_ADMIN || user?.role == UserRole.ADMIN) {', 1)[1].split('app.repository.logout()', 1)[0]
        self.assertIn('app.repository.requireActiveSession()', block)
        self.assertIn('current.role != UserRole.SUPER_ADMIN && current.role != UserRole.ADMIN', block)
        self.assertIn('Intent(ctx, BackupActivity::class.java)', block)
        self.assertLess(block.index('current.role != UserRole.SUPER_ADMIN && current.role != UserRole.ADMIN'), block.index('Intent(ctx, BackupActivity::class.java)'))
    def test_group_state_and_guard(self):
        self.assertIn('if (expanded) HubItems(items, ctx)', M)
        self.assertIn('onClick = { openItem(ctx, item) }', M)
        self.assertLess(M.index('val current = AlTamamApp.instance.repository.requireActiveSession()'), M.index('startActivity(Intent(ctx, item.targetActivity)'))
        self.assertIn('expanded = !expanded', M)
        self.assertIn('rememberSaveable { mutableStateOf(false) }', M)
        self.assertIn('AlTamamApp.instance.repository.requireActiveSession()', M)
        self.assertIn('item.adminOnly && current.role != UserRole.ADMIN && current.role != UserRole.SUPER_ADMIN', M)

if __name__ == '__main__': unittest.main()
