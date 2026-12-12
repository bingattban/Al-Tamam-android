from pathlib import Path
import unittest
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[1]
SRC = ROOT / 'app/src'
P = SRC / 'main/java/com/altamam/app'
A = '{http://schemas.android.com/apk/res/android}'

class AppDiagnosticsChecks(unittest.TestCase):
    def test_debug_only_logcat(self):
        app = (P / 'AlTamamApp.kt').read_text()
        logger = (P / 'util/AppDiagnostics.kt').read_text()
        self.assertIn('applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0', app)
        self.assertIn('sink = if (debuggable) writer else null', logger)
        self.assertIn('Log.i(AppDiagnostics.TAG, message)', app)
        self.assertIn('Log.e(AppDiagnostics.TAG, message)', app)
        self.assertIn('const val TAG = "AlTamam"', logger)

    def test_logsender_permissions_debug_only(self):
        def permissions(variant):
            root = ET.parse(SRC / variant / 'AndroidManifest.xml').getroot()
            return {e.get(A + 'name') for e in root.findall('uses-permission')}
        debug = permissions('debug')
        self.assertEqual(debug, {'android.permission.FOREGROUND_SERVICE',
                                 'android.permission.FOREGROUND_SERVICE_DATA_SYNC'})
        self.assertFalse(debug & permissions('main'))
        self.assertFalse((SRC / 'release/AndroidManifest.xml').exists())

    def test_no_explicit_logsender_dependency_or_read_logs(self):
        gradle = (ROOT / 'app/build.gradle.kts').read_text().lower()
        self.assertNotIn('logsender', gradle)
        for manifest in SRC.rglob('AndroidManifest.xml'):
            self.assertNotIn('android.permission.READ_LOGS', manifest.read_text())

    def test_maintenance_order_and_failure_preserved(self):
        body = (P / 'AlTamamApp.kt').read_text().split('internal fun runDailyMaintenance()', 1)[1].split('fun requestRolloverCatchUp()', 1)[0]
        self.assertLess(body.index('localRepository.runTrustedScheduledRollover()'), body.index('localRepository.runTrustedDailyBackup()'))
        self.assertIn('AppDiagnostics.failure(Event.MAINTENANCE_FAILED, failure)', body)
        self.assertIn('throw failure', body)

    def test_worker_operation_coverage(self):
        expected = {
            'ExcelImportActivity.kt': ('IMPORT_PREVIEW', 'IMPORT_COMMIT'),
            'ReportsActivity.kt': ('REPORT_GENERATION', 'PDF_EXPORT', 'PDF_PREVIEW', 'PDF_PAGE'),
            'MonthlyRosterFragment.kt': ('MONTHLY_EXCEL_EXPORT',),
        }
        for file, operations in expected.items():
            source = (P / 'ui' / file).read_text()
            for operation in operations:
                with self.subTest(operation=operation):
                    self.assertEqual(source.count(f'AppDiagnostics.track(Operation.{operation})'), 1)

    def test_worker_diagnostics_use_only_fixed_operation_names(self):
        logger = (P / 'util/AppDiagnostics.kt').read_text()
        self.assertIn('fun <T> track(operation: Operation, task: () -> T): T', logger)
        self.assertIn('private fun emitName(name: String, failure: Throwable?)', logger)
        self.assertIn('throw failure', logger)
        self.assertNotIn('failure.message', logger)
        self.assertNotIn('failure.stackTrace', logger)

    def test_scheduler_failures_are_diagnosed(self):
        job = (P / 'util/DailyBackupJob.kt').read_text()
        alarm = (P / 'util/RolloverScheduler.kt').read_text()
        self.assertIn('scheduler.schedule(info) != JobScheduler.RESULT_SUCCESS', job)
        self.assertIn('Event.DAILY_JOB_SCHEDULE_FAILED', job)
        self.assertIn('Event.DAILY_JOB_QUEUE_FAILED', job)
        self.assertIn('Event.ROLLOVER_SCHEDULE_FAILED', alarm)

    def test_excel_reader_does_not_trust_exception_language(self):
        source = (P / 'util/ExcelHelper.kt').read_text()
        wrapper = source.split('fun readXlsxRows(', 1)[1].split('private fun readValidatedXlsxRows(', 1)[0]
        self.assertIn('catch (e: ExcelReadException)', wrapper)
        self.assertIn('catch (_: Exception)', wrapper)
        self.assertNotIn('.message', wrapper)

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
