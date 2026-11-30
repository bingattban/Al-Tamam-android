"""Source contracts only; real Compose compiler/device tests require Gradle and Android SDK."""
from pathlib import Path
import unittest
import xml.etree.ElementTree as ET
ROOT = Path(__file__).resolve().parents[1]
UI = ROOT / 'app/src/main/java/com/altamam/app/ui'
def source(name): return (UI/name).read_text()

class ComposeMigration(unittest.TestCase):
    def test_compiler_version_and_ui_dependencies(self):
        build = (ROOT/'app/build.gradle.kts').read_text()
        catalog = (ROOT/'gradle/libs.versions.toml').read_text()
        self.assertIn('id = "org.jetbrains.kotlin.plugin.compose", version.ref = "kotlin"', catalog)
        self.assertIn('alias(libs.plugins.compose.compiler)', build)
        self.assertIn('compose = true', build)
        self.assertIn('androidx.compose.material3:material3:1.3.1', build)
        self.assertNotIn('force("androidx.lifecycle:lifecycle-runtime-ktx:2.3.1")', build)
    def test_real_native_screen_content(self):
        for name in ('HomeFragment.kt','MonthlyRosterFragment.kt','ManagementFragment.kt','SettingsFragment.kt','LoginActivity.kt','DailyAttendanceActivity.kt'):
            text = source(name)
            for token in ('ComposeView(', 'setContent {', 'AlTamamTheme', 'Text(', 'DisposeOnViewTreeLifecycleDestroyed'):
                self.assertIn(token,text,name)
    def test_theme_keeps_rtl_and_existing_fonts(self):
        theme = source('compose/AlTamamTheme.kt')
        for token in ('LayoutDirection.Rtl', 'R.font.cairo_regular', 'R.font.tajawal_regular', 'val heading = cairo', 'val body = tajawal'):
            self.assertIn(token,theme)
    def test_lazy_lists_and_monthly_historical_symbols(self):
        daily, month = source('DailyAttendanceActivity.kt'), source('MonthlyRosterFragment.kt')
        self.assertIn('LazyColumn(',daily)
        self.assertIn('itemsIndexed(filtered, key = { _, emp -> emp.id })',daily)
        self.assertIn('LazyColumn(',month)
        self.assertIn('row.daySymbol(d)',month)
        self.assertIn('row.dayStatuses[d]',month)
        self.assertIn('data.loadedOwner != (user.sessionOwnerId to user.authVersion)', (ROOT/'app/src/main/java/com/altamam/app/ui/state/MonthlyRosterViewModel.kt').read_text())
    def test_quick_dialog_is_not_a_route_and_requires_confirmation(self):
        quick = source('QuickAttendanceDialog.kt')
        for token in ('Dialog(onDismissRequest', 'SecureFlagPolicy.SecureOn', 'repo.commitQuickAttendance(p)'):
            self.assertIn(token,quick)
        self.assertIn('s.preview !== p || s.input != p.input || !p.canCommit',source('state/QuickAttendanceState.kt'))
        self.assertIn('quickDialog?.Content()',source('DailyAttendanceActivity.kt'))
        self.assertNotIn('QuickAttendance',source('ManagementFragment.kt'))
    def test_xml_is_well_formed_and_obsolete_login_removed(self):
        main = ROOT/'app/src/main'
        self.assertFalse((main/'res/layout/activity_login.xml').exists())
        self.assertNotIn('ActivityLoginBinding',source('LoginActivity.kt'))
        for p in main.rglob('*.xml'): ET.parse(p)

if __name__ == '__main__': unittest.main()
