from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[1]
P = ROOT / 'app/src/main/java/com/altamam/app'


class FieldRuntimeExportChecks(unittest.TestCase):
    def test_field_export_uses_exact_isolated_package_and_fixed_sink(self):
        helper = (P / 'util/FieldDiagnostics.kt').read_text()
        journal = (P / 'util/FieldRuntimeJournal.kt').read_text()
        app = (P / 'AlTamamApp.kt').read_text()
        self.assertIn('PACKAGE = "com.altamam.app.acceptance"', helper)
        self.assertIn('context.packageName == PACKAGE', helper)
        self.assertIn('ApplicationInfo.FLAG_DEBUGGABLE', helper)
        self.assertIn('context.noBackupFilesDir', helper)
        self.assertIn('FieldDiagnostics.record(failed, message)', app)
        self.assertIn('FieldDiagnostics.initialize(this)', app)
        self.assertIn('apkSha256=', helper)
        self.assertIn('openOutputStream(uri, "wt")', helper)
        self.assertIn('maxBytes in 512..65536', journal)
        self.assertNotIn('READ_LOGS', helper)
        self.assertNotIn('Runtime.getRuntime()', helper)
        for name in ('LoginActivity.kt', 'SettingsFragment.kt'):
            source = (P / 'ui' / name).read_text()
            self.assertIn('ActivityResultContracts.CreateDocument("text/plain")', source)
            self.assertIn('FieldDiagnostics.enabled(', source)
            self.assertIn('تصدير سجل التشغيل', source)
