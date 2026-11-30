import unittest
import xml.etree.ElementTree as ET
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
MAIN = ROOT / 'app/src/main'
SRC = MAIN / 'java/com/altamam/app'

class FinalLocalChecks(unittest.TestCase):
    def test_backup_rules_exclude_private_data_and_device_transfer(self):
        ns = '{http://schemas.android.com/apk/res/android}'
        app = ET.parse(MAIN / 'AndroidManifest.xml').getroot().find('application')
        self.assertEqual(app.get(ns+'allowBackup'), 'false')
        self.assertEqual(app.get(ns+'fullBackupContent'), '@xml/backup_rules')
        self.assertEqual(app.get(ns+'dataExtractionRules'), '@xml/data_extraction_rules')
        domains = {'root','file','database','sharedpref','external','device_root','device_file','device_database','device_sharedpref'}
        def excluded(node):
            return {e.get('domain') for e in node.findall('exclude') if e.get('path') == '.'}
        self.assertEqual(excluded(ET.parse(MAIN / 'res/xml/backup_rules.xml').getroot()), domains)
        modern = ET.parse(MAIN / 'res/xml/data_extraction_rules.xml').getroot()
        for section in ('cloud-backup','device-transfer'):
            self.assertEqual(excluded(modern.find(section)), domains)
    def test_reminder_is_presentation_only_and_lifecycle_bound(self):
        main = (SRC/'ui/MainActivity.kt').read_text()
        repo = (SRC/'data/AlTamamRepository.kt').read_text()
        alert = repo.split('override fun getSmartNotifications()',1)[1].split('override fun getAnalytics(',1)[0]
        projection=(SRC/'data/local/NotificationProjection.kt').read_text()
        self.assertIn('buildSmartNotifications(',alert)
        self.assertIn('expirationDate = endD',projection)
        self.assertNotIn('notificationLeadMinutes',projection)
        self.assertNotIn('notificationLeadMinutes',alert)
        model = (SRC/'ui/state/NotificationsViewModel.kt').read_text()
        self.assertIn('AlertPresentationPolicy.isDue',model)
        self.assertIn('AlertPresentationPolicy.nextRefreshMillis',model)
        self.assertIn('notificationLeadMinutes',main)
        self.assertIn('removeCallbacks(notificationRefresh)',main)
        self.assertIn('override fun onPause()',main)
        self.assertIn('notificationsModel.pause()',main)
        self.assertIn('pending = null',model)
        self.assertIn('result.fold',model)
    def test_import_preview_snapshot_and_actor_binding(self):
        repo = (SRC/'data/AlTamamRepository.kt').read_text()
        preview = repo.split('override fun previewExcelImport(',1)[1].split('override fun commitExcelImport(',1)[0]
        commit = repo.split('override fun commitExcelImport(',1)[1].split('override fun listEmployeesForReporting(',1)[0]
        self.assertIn('db.beginTransaction()',preview)
        self.assertEqual(preview.count('verifyTransactionActor(db, actor)'),2)
        self.assertIn('ownerId = actor.id, authVersion = actor.authVersion',preview)
        planner=(SRC/'util/EmployeeImportPlanner.kt').read_text()
        self.assertIn('previewOwnerId = ownerId',planner)
        self.assertIn('previewAuthVersion = authVersion',planner)
        self.assertLess(preview.index('db.beginTransaction()'),preview.index('readImportLookupSnapshot(db)'))
        self.assertLess(preview.index('planEmployeeImport('),preview.rindex('verifyTransactionActor(db, actor)'))
        self.assertLess(commit.index('preview.previewOwnerId != actor.id'),commit.index('db.insertOrThrow("import_runs"'))
    def test_password_not_saved_in_activity_state(self):
        ui = (SRC/'ui/LoginActivity.kt').read_text()
        self.assertIn('private var password by mutableStateOf("")',ui)
        self.assertIn('isSaveEnabled = false',ui)
        self.assertNotIn('rememberSaveable { mutableStateOf',ui)
        self.assertIn('PasswordVisualTransformation()',ui)
        self.assertIn('FLAG_SECURE',ui)
        self.assertIn('password = ""',ui.split('override fun onDestroy()',1)[1])
    def test_settings_refresh_and_reject_out_of_range(self):
        ui = (SRC/'ui/SettingsFragment.kt').read_text()
        repo = (SRC/'data/AlTamamRepository.kt').read_text()
        self.assertIn('refreshAlertPresentation()',ui)
        self.assertIn('settings.notificationLeadMinutes !in 0..1440',repo)
        self.assertIn('model.leadMinutes() == null',ui)
        vm = (SRC/'ui/state/SettingsViewModel.kt').read_text()
        self.assertIn('takeIf { it in 0..1440 }',vm)
        self.assertIn('val leadMinutes = leadMinutes() ?: return null',vm)

if __name__ == '__main__': unittest.main()
