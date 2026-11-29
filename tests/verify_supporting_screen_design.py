"""UI-06 source contracts; device rendering and Compose compilation are separate."""
import unittest
from pathlib import Path
UI = Path(__file__).resolve().parents[1] / 'app/src/main/java/com/altamam/app/ui'
class SupportingDesign(unittest.TestCase):
    def test_settings_actions_remain_bound_to_owner(self):
        s=(UI/'SettingsFragment.kt').read_text()
        for t in ('TamamSectionHeader("الحساب الحالي"', 'TamamSectionHeader("حفظ التفضيلات"', 'if (sound) "مفعلة" else "متوقفة"', 'model.edit(ownerNow()) { it.copy(sound = value) }', 'enabled = !saving', 'else saveSettings()', 'model.matches(owner)', 'app.repository.logout()'):
            self.assertIn(t,s)
        self.assertEqual(s.count('else saveSettings()'),1)
    def test_backup_warning_and_roles(self):
        s=(UI/'BackupActivity.kt').read_text().split('private fun BackupScreen()',1)[1].split('private fun configureDailyBackup()',1)[0]
        for t in ('TamamSectionHeader("نسخة مشفرة"', 'TamamSectionHeader("فحص السلامة"', 'TamamBanner("تنبيه قبل الاستعادة"', 'tone = TamamBannerTone.WARNING', 'startBackupAction("restore") }, enabled = !state.busy', 'for (index in 0..6)', 'for (index in 0..2)'):
            self.assertIn(t,s)
        self.assertEqual(s.count('if (canExportFullBackup) item'),4)
    def test_audit_table_and_secure_confirmation(self):
        s=(UI/'AuditLogActivity.kt').read_text()
        for t in ('TamamSectionHeader("البحث في العمليات"', 'TamamRosterTable(if (loading) emptyList() else logs', 'key = { it.id }', 'if (canDelete) Box', 'SecureFlagPolicy.SecureOn', 'verticalScroll(rememberScrollState())', 'TamamBanner("حذف نهائي"', 'model.beginDeletion(request, ownerNow(), password.isNotEmpty())', 'repo.deleteAuditLog(entry.id, currentPassword)'):
            self.assertIn(t,s)
    def test_notification_summary_preserves_read_actions(self):
        s=(UI/'MainActivity.kt').read_text().split('private fun NotificationDialog',1)[1]
        for t in ('TamamSectionHeader("إجمالي التنبيهات:', 'notifs.count { !it.isRead }', 'notifs.count { it.isRead }', 'MaterialTheme.colorScheme.onPrimaryContainer', 'items(notifs, key = { it.id })', 'TamamStatusPill(text = tag', 'if (n.isRead) "مقروء" else "غير مقروء"'):
            self.assertIn(t,s)
        self.assertEqual(s.count('if (notificationSessionValid(notifs))'),2)
    def test_warning_uses_shared_palette(self):
        s=(UI/'compose/TamamMessageDialog.kt').read_text()
        for t in ('if (warning) ButtonDefaults.buttonColors', 'containerColor = ext.warningContainer', 'readableForeground(ext.warning, ext.warningContainer)', 'else ButtonDefaults.buttonColors()', 'SecureFlagPolicy.SecureOn'):
            self.assertIn(t,s)
        self.assertEqual(s.count('onClick = onConfirm'),2)
if __name__=='__main__': unittest.main()
