"""Source-level regressions for the third incremental Compose migration.
These checks cannot substitute for Android compilation or UI instrumentation.
"""
import unittest
from pathlib import Path
import xml.etree.ElementTree as ET
MAIN = Path(__file__).resolve().parents[1] / 'app/src/main'
UI = MAIN / 'java/com/altamam/app/ui'

def source(name): return (UI / name).read_text()

class ComposeStage3(unittest.TestCase):
    def test_main_navigation_and_retained_fragment_lifecycle(self):
        s = source('MainActivity.kt')
        for token in ('NavigationBar(', 'NavigationBarItem(', 'selectedTab == id', 'verifySessionOrRedirect()', 'supportFragmentManager.isStateSaved', 'outState.putInt("selected_tab", selectedTab)', 'findFragmentById(R.id.fragmentContainer)', 'replace(R.id.fragmentContainer, fragment)'):
            self.assertIn(token, s)
        for name in ('HomeFragment', 'MonthlyRosterFragment', 'ManagementFragment', 'SettingsFragment'):
            self.assertIn(name+'()', s)
        layout = ET.parse(MAIN/'res/layout/activity_main.xml').getroot()
        self.assertEqual([c.tag for c in layout], ['FrameLayout','androidx.compose.ui.platform.ComposeView'])
        self.assertFalse((MAIN/'res/menu/bottom_nav_menu.xml').exists())
        ids = ET.parse(MAIN/'res/values/navigation_ids.xml').getroot()
        self.assertEqual({c.get('name') for c in ids}, {'nav_home','nav_monthly','nav_management','nav_settings'})
        for n in ('home','monthly','management','settings'):
            self.assertTrue((MAIN/f'res/drawable/nav_{n}_compose.xml').exists())
    def test_notification_dialog_session_and_stale_request(self):
        s = source('MainActivity.kt')
        model = source('state/NotificationsViewModel.kt')
        for token in ('NotificationDialog(it)', 'SecureFlagPolicy.SecureOn', 'notificationsModel.closeDialog()', 'notificationsModel.finish(request, owner, result', 'notificationsModel.canRead(notifs, user.sessionOwnerId to user.authVersion, DateUtils.today())', 'if (notificationSessionValid(notifs))', 'markNotificationRead(n.id, it)', 'notifs.forEach { app.sessionManager.markNotificationRead(it.id, actor) }', 'refreshNotificationCounterAsync()'):
            self.assertIn(token, s)
        for token in ('pending !== request', 'owner != request.owner', 'currentOwner != request.owner', 'state.value.dialog === snapshot', 'pending = null'):
            self.assertIn(token, model)
        self.assertNotIn('MaterialAlertDialogBuilder', s)
    def test_profile_read_only_and_preserves_history(self):
        s = source('EmployeeProfileDialog.kt')
        for token in ('DialogFragment()', 'FLAG_SECURE', 'isSaveEnabled = false', 'runAuthorizedTask(', 'getEmployeeProfile(id)', 'getEmployeePeriodDetails(employeeId, from, to)', 'profile.membershipPeriods', 'profile.statusTotals', 'profile.history', 'profile.recentDailyLogs', 'pendingOriginType', 'model.close()', 'model.finishPeriod(request, result)'):
            self.assertIn(token,s)
        self.assertNotIn('MaterialAlertDialogBuilder',s)
        self.assertNotIn('repo.approve',s)
    def test_home_list_retains_columns_and_rechecks_owner(self):
        s = source('HomeFragment.kt')
        for token in ('ReadOnlyListDialog(selection: SelectedList)', 'itemsIndexed(rows', 'horizontalScroll(horizontal)', '"الرقم (تسلسلي)", "الرقم (ع)", "الرتبة", "الاسم", "الشفت"', '"المدة"', 'row.contextualStatusName', 'row.streak?.formatArabic()', 'user.sessionOwnerId != data.owner', 'user.authVersion != data.revision', 'data.date != DateUtils.today()', 'showEmployeeProfileDialog(ctx, employeeId)'):
            self.assertIn(token,s)
        self.assertNotIn('MaterialAlertDialogBuilder',s)
    def test_status_shift_forms_preserve_repository_optimistic_checks(self):
        s = source('StatusesShiftsActivity.kt')
        for token in ('StatusEditor(edit: StatusEdit)', 'ShiftEditor(edit: ShiftEdit)', 'repo.addCustomStatus(n, sy, c)', 'repo.updateCustomStatus(existing.id, n, sy, c, existing)', 'repo.addShift(n)', 'repo.renameShift(existing.id, n, existing.name)', 'repo.archiveOrDeleteCustomStatus(st.id, st)', 'repo.getStatusDefinitionHistory(st.id)', 'dismissOnBackPress = !saving'):
            self.assertIn(token,s)
        self.assertNotIn('MaterialAlertDialogBuilder',s)
    def test_change_password_secure_and_logout(self):
        s = source('SettingsFragment.kt')
        for token in ('ChangePasswordDialog(owner: Pair<String, Long>)', 'SecureFlagPolicy.SecureOn', 'PasswordVisualTransformation()', 'owner != (current.sessionOwnerId to current.authVersion)', 'repo.changeOwnPassword(old, new, confirm)', 'old = ""; new = ""; confirm = ""', 'redirectAfterPasswordChange()'):
            self.assertIn(token,s)
        self.assertNotIn('rememberSaveable',s)
        self.assertNotIn('MaterialAlertDialogBuilder',s)
if __name__=='__main__': unittest.main()
