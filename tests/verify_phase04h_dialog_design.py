"""Source-level design contracts; not Android runtime tests."""
import unittest
from pathlib import Path
UI = Path(__file__).resolve().parents[1] / 'app/src/main/java/com/altamam/app/ui'
class DialogDesign(unittest.TestCase):
    def test_shared_dialog(self):
        s = (UI/'compose/TamamMessageDialog.kt').read_text()
        for token in ('SecureFlagPolicy.SecureOn', 'verticalScroll(rememberScrollState())', 'TamamDesignTokens.dialogTextMaxHeight', 'onDismissRequest = onDismiss', 'if (negative != null)', 'if (warning)', 'ic_tamam_warning', 'TamamReadableAccent(LocalAlTamamColors.current.warning)'):
            self.assertIn(token, s)
        self.assertEqual(s.count('heightIn(min = TamamDesignTokens.actionMinHeight)'), 3)
        self.assertEqual(s.count('onClick = onConfirm'), 2)
        self.assertIn('onClick = onDismiss', s)
    def test_quick_confirmation(self):
        s = (UI/'QuickAttendanceDialog.kt').read_text().split('state.confirmation?.let { p ->', 1)[1].split('private fun GrantDialog', 1)[0]
        for token in ('TamamMessageDialog(', 'p.date', 'p.ready.size', 'it.excluded', 'it.alreadyApproved && !it.excluded', 'p.warnings.joinToString', 'onDismiss = { model.cancelConfirmation() }', 'onConfirm = { commit(p) }', 'warning = p.warnings.isNotEmpty()'):
            self.assertIn(token, s)
        self.assertNotIn('AlertDialog(', s)
    def test_grant_scroll_and_validation(self):
        s = (UI/'QuickAttendanceDialog.kt').read_text().split('private fun GrantDialog', 1)[1].split('private fun refresh', 1)[0]
        for token in ('SecureFlagPolicy.SecureOn', 'verticalScroll(rememberScrollState())', 'model.applyGrant(p, row, QuickGrantInput(value, reason))', 'enabled = end != null && reason.isNotBlank()', 'model.cancelGrant()'):
            self.assertIn(token, s)
    def test_notifications_summary(self):
        s = (UI/'MainActivity.kt').read_text().split('private fun NotificationDialog', 1)[1]
        for token in ('notifs.count { !it.isRead }', 'notifs.count { it.isRead }', 'if (n.isRead) "مقروء" else "غير مقروء"', 'TamamEmptyState(', 'items(notifs, key = { it.id })', 'TamamStatusPill(text = tag', 'SecureFlagPolicy.SecureOn'):
            self.assertIn(token, s)
    def test_notifications_owner_guard(self):
        s = (UI/'MainActivity.kt').read_text().split('private fun NotificationDialog', 1)[1]
        self.assertEqual(s.count('if (notificationSessionValid(notifs))'), 2)
        self.assertIn('markNotificationRead(n.id, it)', s)
        self.assertIn('notifs.forEach { app.sessionManager.markNotificationRead(it.id, actor) }', s)
        self.assertEqual(s.count('notificationsModel.afterMarkRead()'), 2)
        self.assertIn('n.employeeId?.let { UiHelper.showEmployeeProfileDialog', s)
if __name__ == '__main__': unittest.main()
