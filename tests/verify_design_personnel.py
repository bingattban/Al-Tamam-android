"""04E source regression contracts; not an Android rendering test."""
from pathlib import Path
import unittest
ROOT = Path(__file__).resolve().parents[1]
UI = ROOT / 'app/src/main/java/com/altamam/app/ui'
PERSONNEL = (UI / 'PersonnelActivity.kt').read_text()
PROFILE = (UI / 'EmployeeProfileDialog.kt').read_text()

class PersonnelDesign(unittest.TestCase):
    def test_actions_adapt_without_changing_roster(self):
        for token in ('maxWidth >= 540.dp && LocalDensity.current.fontScale < TamamDesignTokens.largeFontScale', 'PersonnelActions(actionsEnabled, Modifier.weight(2f))', 'RejoinAction(actionsEnabled, Modifier.fillMaxWidth())', 'val actionsEnabled = !loading && !mutationBusy', 'heightIn(min = TamamDesignTokens.actionMinHeight)', 'maxWidth < 300.dp || LocalDensity.current.fontScale >= TamamDesignTokens.largeFontScale', 'heightIn(max = controlsHeight).verticalScroll', 'TamamRosterTable(employees', '"الاسم" to 190, "الشفت" to 90'):
            self.assertIn(token, PERSONNEL)
    def test_search_and_loading(self):
        self.assertIn('if (model.search("")) refreshList()', PERSONNEL)
        self.assertIn('if (loading) "جاري تحميل الأسماء..." else "عدد النتائج:', PERSONNEL)
        self.assertIn('if (loading || mutationBusy)', PERSONNEL)
    def test_editor_retains_secure_effective_date(self):
        for token in ('"البيانات الأساسية"', '"الشفت والتاريخ الوظيفي"', 'TamamDesignTokens.dialogTextMaxHeight', 'SecureFlagPolicy.SecureOn', 'تاريخ سريان التغيير: $effectiveDate', 'expectedVersion = emp.version', 'duplicateNameConfirmed = duplicateNameConfirmed', 'TamamBanner("تحقق من البيانات"'):
            self.assertIn(token, PERSONNEL)
    def test_selection_scope_and_bounded_lazy_list(self):
        s = PERSONNEL.split('private fun MemberSelection', 1)[1].split('private fun confirmMembershipChange', 1)[0]
        for token in ('val visibleSelected = filtered.count { it.id in selected }', 'val hiddenSelected = selected.size - visibleSelected', 'خارج نتائج البحث: $hiddenSelected (يشملهم التأكيد)', 'selected.clear()', 'if (request.rejoin) selected.clear()', 'LazyColumn(Modifier.heightIn(max = TamamDesignTokens.dialogTextMaxHeight)', 'itemsIndexed(filtered', 'request.people.filter { it.id in selected }', 'ownerValid(request.owner)'):
            self.assertIn(token, s)
        self.assertIn('val versions = people.associate { it.id to it.version }', PERSONNEL)
    def test_profile_history_and_status_colors(self):
        for token in ('للقراءة فقط', 'LocalConfiguration.current.screenHeightDp', 'items(periodLines)', 'items(profile.membershipPeriods)', 'items(profile.history)', 'items(profile.recentDailyLogs)', 'h.effectiveDate', 'h.changedByName', 'h.employeeCode', 'h.rank', 'h.shiftName', 'rec.approvedByName', 'profile.currentStatus.colorHex', 'st.textColorHex', 'FLAG_SECURE', 'isSaveEnabled = false', 'getEmployeePeriodDetails(employeeId, from, to)'):
            self.assertIn(token, PROFILE)
        self.assertNotIn('rememberSaveable', PROFILE)

if __name__ == '__main__': unittest.main()
