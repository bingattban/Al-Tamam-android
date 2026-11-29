"""Regression guards for audited Compose source. Device behavior requires Android."""
import re
import unittest
from pathlib import Path
P=Path(__file__).resolve().parents[1]/'app/src/main/java/com/altamam/app'
def src(path): return (P/path).read_text()
class FinalComposeAudit(unittest.TestCase):
    def test_session_pinned_to_screen_owner(self):
        s=src('ui/BaseAuthActivity.kt')
        self.assertIn('boundOwner',s)
        self.assertIn('boundOwner != null && boundOwner != owner',s)
        self.assertLess(s.index('boundOwner != null && boundOwner != owner'),s.index('activeUser = current'))
    def test_large_selection_lazy_and_searchable(self):
        s=src('ui/compose/AlTamamTheme.kt')
        for t in ('options.size > 12','LazyColumn','searchQuery','QuickAttendanceParser.normalize','selected in options','SecureFlagPolicy.SecureOn'):
            self.assertIn(t,s)
    def test_monthly_filter_cannot_consume_whole_grid(self):
        s=src('ui/MonthlyRosterFragment.kt')
        for t in ('BoxWithConstraints','heightIn(max = filtersHeight)','verticalScroll(rememberScrollState())','Modifier.weight(1f)'):
            self.assertIn(t,s)
        cap = re.search(r"val filtersHeight = maxHeight \* ([0-9.]+)f", s)
        self.assertIsNotNone(cap)
        self.assertGreater(float(cap.group(1)), 0)
        self.assertLessEqual(float(cap.group(1)), 0.40)
    def test_root_setup_is_not_on_ui_thread(self):
        s=src('ui/LoginActivity.kt')
        coordinator=src('ui/state/LoginCoordinator.kt')
        self.assertIn('runCatching { auth.completeLocalRootSetup(secret, repeated) }',coordinator)
        self.assertIn('worker.execute {',coordinator)
        self.assertIn('coordinator.completeSetup(secret, repeated)',s)
        self.assertNotIn('Thread {',s)
        self.assertIn('enabled = !busy',s[s.index('private fun RootSetupDialog'):])
    def test_pdf_retry_keeps_requested_page(self):
        s=src('ui/ReportsActivity.kt')
        self.assertIn('requestedPageIndex = index',s)
        self.assertIn('loadPage(pdf, requestedPageIndex)',s)
        self.assertIn('remember(bitmap) { bitmap.asImageBitmap() }',s)
    def test_font_settings_update_chrome_without_legacy_tree_walk(self):
        self.assertNotIn('applyFontTree',src('util/FontHelper.kt'))
        self.assertNotIn('applyFontTree',src('ui/BaseAuthActivity.kt'))
        s=src('ui/MainActivity.kt')
        self.assertIn('internal fun refreshAlertPresentation() {',s)
        self.assertIn('syncAppearance()',s.split('internal fun refreshAlertPresentation() {',1)[1].split('}',1)[0])
    def test_profile_period_is_lazy_not_one_unbounded_text(self):
        s=src('ui/EmployeeProfileDialog.kt')
        self.assertIn('val periodLines: List<String>',src('ui/state/EmployeeProfileState.kt'))
        self.assertIn('state.periodLines',s)
        self.assertIn('items(periodLines)',s)
    def test_dialog_interaction_respects_session(self):
        s=src('ui/compose/AlTamamTheme.kt')
        self.assertIn('SecureFlagPolicy.SecureOn',s)
        self.assertIn('if (enabled && options.isNotEmpty())',s)
    def test_backup_blocks_overlapping_file_operations(self):
        s=src('ui/BackupActivity.kt')
        vm=src('ui/state/BackupViewModel.kt')
        self.assertIn('bound != currentOwner || s.busy',vm)
        self.assertIn('state.value.request === request',vm)
        self.assertIn('BackupPhase.RESTORING',vm)
        self.assertIn('enabled = !state.busy',s)
        self.assertIn('if (operationBusy || restoring) {\n                LinearProgressIndicator',s)
    def test_calendar_uses_actual_week_alignment(self):
        s=src('ui/CalendarAnalyticsActivity.kt')
        self.assertEqual(s.count('DateUtils.calendarWeeks(month)'),2)
        self.assertIn('CalendarWeekdayHeader()',s)
        self.assertNotIn('(1..month.lengthOfMonth()).chunked(7)',s)
    def test_keyboard_resizes_form_activities(self):
        import xml.etree.ElementTree as ET
        root=ET.parse(P.parents[3]/'AndroidManifest.xml').getroot()
        ns='{http://schemas.android.com/apk/res/android}'
        activities=root.findall('./application/activity')
        self.assertTrue(activities)
        for activity in activities:
            self.assertEqual(activity.get(ns+'windowSoftInputMode'),'adjustResize',activity.get(ns+'name'))
if __name__=='__main__': unittest.main()
