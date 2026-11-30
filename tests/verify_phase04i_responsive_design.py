"""Source-level constraints for small windows; device rendering is separate."""
from pathlib import Path
import unittest
UI = Path(__file__).resolve().parents[1] / 'app/src/main/java/com/altamam/app/ui'
class ResponsiveDesign(unittest.TestCase):
    def test_import_controls_scroll_with_preview(self):
        s=(UI/'ExcelImportActivity.kt').read_text().split('private fun ImportScreen()',1)[1].split('private fun confirmImport()',1)[0]
        self.assertEqual(s.count('LazyColumn('),1)
        self.assertLess(s.index('LazyColumn(Modifier.weight(1f)'),s.index('chooseFile()'))
        self.assertLess(s.index('confirmImport()'),s.index('items(p.validNewRows)'))
        self.assertIn('enabled = !state.busy',s)
        self.assertIn('item { LinearProgressIndicator',s)
    def test_quick_short_window(self):
        s=(UI/'QuickAttendanceDialog.kt').read_text()
        for token in ('fillMaxHeight(0.92f).imePadding()', 'maxHeight < 360.dp || LocalDensity.current.fontScale >= TamamDesignTokens.largeFontScale','if (!compact) header()', 'if (!compact) footer()', 'if (compact) item(key = "quick-header") { header() }', 'item(key = "quick-input")', 'if (compact) item(key = "quick-footer") { footer() }', 'enabled = !busy && preview?.canCommit == true','securePolicy = SecureFlagPolicy.SecureOn','dismissOnBackPress = !busy'):
            self.assertIn(token,s)
        self.assertEqual(s.count('onClick = { confirm() }'),1)
    def test_correction_adaptive_dates(self):
        s=(UI/'CorrectionActivity.kt').read_text()
        for token in ('maxWidth < 340.dp || LocalDensity.current.fontScale >= TamamDesignTokens.largeFontScale','startButton(Modifier.fillMaxWidth())','endButton(Modifier.fillMaxWidth())','startButton(Modifier.weight(1f))','endButton(Modifier.weight(1f))','if (model.startDate(it)) loadExistingRange()', 'if (model.endDate(it)) loadExistingRange()','enabled = !busy'):
            self.assertIn(token,s)
        self.assertEqual(s.count('TamamDateButton('),2)
    def test_date_picker_input_alternative(self):
        s=(UI/'compose/TamamDateButton.kt').read_text()
        for token in ('configuration.screenHeightDp < 480','configuration.screenWidthDp < 360','LocalDensity.current.fontScale >= TamamDesignTokens.largeFontScale','initialDisplayMode = if (compact) DisplayMode.Input else DisplayMode.Picker','showModeToggle = true','SecureFlagPolicy.SecureOn','atStartOfDay(ZoneOffset.UTC)','atZone(ZoneOffset.UTC).toLocalDate()','enabled = state.selectedDateMillis != null'):
            self.assertIn(token,s)
    def test_monthly_and_ime_contracts(self):
        s=(UI/'MonthlyRosterFragment.kt').read_text()
        self.assertEqual(s.count('.pinnedName(horizontal, prefixPx)'),2)
        self.assertIn('.imePadding()',s)
        m=(UI.parents[4]/'AndroidManifest.xml').read_text()
        self.assertEqual(m.count('android:windowSoftInputMode="adjustResize"'),13)
if __name__=='__main__': unittest.main()
