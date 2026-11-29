"""04G presentation-only source contracts; not a Compose device rendering test."""
import re
import unittest
from pathlib import Path
UI = Path(__file__).resolve().parents[1] / 'app/src/main/java/com/altamam/app/ui'
def read(name): return (UI/(name+'.kt')).read_text()
class AdministrationDesign(unittest.TestCase):
    def test_management_navigation_remains_role_guarded(self):
        s=read('ManagementFragment')
        for token in ('طي القائمة','عرض القائمة','TamamDesignTokens.cardPadding','!it.adminOnly || isAdminOrSuper','repository.requireActiveSession()','current.role != UserRole.ADMIN && current.role != UserRole.SUPER_ADMIN','item.focusSection?.let { putExtra("focus_section", it) }'):
            self.assertIn(token,s)
    def test_adaptive_management_tiles_keep_all_routes(self):
        s=read('ManagementFragment')
        for token in ('maxWidth >= 380.dp && LocalDensity.current.fontScale < TamamDesignTokens.largeFontScale', 'items.chunked(2)', 'if (pair.size == 1)', 'ItemCard(pair.single(), ctx, Modifier.fillMaxWidth(), compact = false)', 'pair.forEach { ItemCard(it, ctx, Modifier.weight(1f), compact = true) }', 'else items.forEach { ItemCard(it, ctx, Modifier.fillMaxWidth(), compact = false) }', 'HubItems(standaloneItems, ctx)'):
            self.assertIn(token,s)
        self.assertNotIn('maxLines =',s.split('private fun ItemCard',1)[1].split('private fun openItem',1)[0])
    def test_administration_semantic_styles(self):
        users=read('UsersActivity')
        for token in ('TamamStatusPill(', 'if (u.isActive) ext.successContainer else ext.dangerContainer', 'if (u.isActive) ext.success else ext.danger', 'TamamSectionHeader("بيانات الحساب"', 'TamamSectionHeader("أمان الحساب"'):
            self.assertIn(token,users)
        catalog=read('StatusesShiftsActivity')
        self.assertIn('TamamSectionHeader(sh.name, iconRes = R.drawable.ic_tamam_calendar)',catalog)
        self.assertIn('Surface(color = bg, contentColor = readableForeground(fg, bg)',catalog)
    def test_personnel_and_profile_sections_preserve_data(self):
        personnel=read('PersonnelActivity')
        for token in ('TamamSectionHeader("البيانات الأساسية"', 'TamamSectionHeader("الشفت والتاريخ الوظيفي"', 'TamamSearchField(query, { query = it }, "بحث بالاسم أو الرقم (ع)")', 'expectedVersion = emp.version', 'request.people.filter { it.id in selected }'):
            self.assertIn(token,personnel)
        profile=read('EmployeeProfileDialog')
        for title in ('فترات العضوية','السجل التاريخي (التنقلات وتغييرات البيانات)','آخر السجلات اليومية'):
            self.assertIn('TamamSectionHeader("'+title+'"',profile)
        self.assertIn('FLAG_SECURE',profile)
    def test_user_cards_preserve_actions_and_names(self):
        s=read('UsersActivity')
        for token in ('Text(u.fullName','اسم المستخدم: ${u.username}','الدور: ${u.role.arabicLabel}','الحالة: ${if (u.isActive)','الحسابات: ${users.size}','model.canManage(u)','if (canManage)','showEditUserDialog(u)','toggleUser(u)','showResetPasswordDialog(u)','confirmDeleteUser(u)','u.isProtectedRoot'):
            self.assertIn(token,s)
    def test_color_palette_preserves_twenty_distinct_choices(self):
        s=read('StatusesShiftsActivity')
        palette=s.split('val palette = listOf(',1)[1].split(')',1)[0]
        self.assertEqual(len(set(re.findall(r'#[0-9A-F]{6}',palette))),20)
        for token in ('((maxWidth.value + 4f) / 52f).toInt().coerceIn(1, 5)','palette.chunked(columns)','repeat(columns - colors.size)','height(48.dp)','selected = checked, enabled = enabled, role = Role.RadioButton','onClick = { onSelect(hex) }','!st.isSystem && !st.isSmartPending','!st.isArchived'):
            self.assertIn(token,s)
        for width in (48, 100, 155, 200, 256, 320):
            cols=max(1,min(5,int((width+4)/52)))
            self.assertGreaterEqual((width-(cols-1)*4)/cols,48)
    def test_audit_clear_search_uses_guarded_request(self):
        s=read('AuditLogActivity')
        for token in ('state.searchQuery.isNotEmpty()','model.search("", ownerNow())?.let(::loadTable) }, enabled = state.deletion == null && !deleting','العمليات المعروضة: ${logs.size}','TamamRosterTable(if (loading) emptyList() else logs','if (canDelete) Box','model.requestDeletion(entry, ownerNow())'):
            self.assertIn(token,s)
    def test_backup_sections_keep_export_role_and_busy_guard(self):
        s=read('BackupActivity').split('private fun BackupScreen()',1)[1].split('private fun configureDailyBackup()',1)[0]
        for label,last,action in [('تصدير النسخ اليومية',6,'exportDailyBackup'),('نسخ الأمان الاحترازية',2,'exportSafetyBackup')]:
            section=s.split('if (canExportFullBackup) item { TamamCard {\n                    TamamSectionHeader("'+label,1)[1].split('} }',1)[0]
            self.assertIn(f'for (index in 0..{last})',section)
            self.assertIn(f'{action}(index) }}, enabled = !state.busy',section)
        self.assertIn('startBackupAction("restore") }, enabled = !state.busy',s)
        self.assertIn('if (operationBusy || restoring)',s)
    def test_settings_groups_keep_single_save_and_cloud_disabled(self):
        s=read('SettingsFragment').split('private fun SettingsScreen',1)[1].split('override fun onDestroyView',1)[0]
        for token in ('TamamSectionHeader("المظهر"','TamamSectionHeader("أمان الجلسة"','TamamSectionHeader("الإشعارات والأصوات"','يحفظ هذا الزر إعدادات المظهر والجلسة والإشعارات معا','model.leadMinutes() == null','else saveSettings()','model.beginTone(ownerNow())','current.role != UserRole.SUPER_ADMIN && current.role != UserRole.ADMIN'):
            self.assertIn(token,s)
        self.assertEqual(s.count('else saveSettings()'),1)
        self.assertNotIn('Supabase',s)
if __name__=='__main__': unittest.main()
