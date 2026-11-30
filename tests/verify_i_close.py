"""Regression wiring for I closure. SQL tests use production schema; UI checks are static."""
import unittest
from pathlib import Path
P=Path(__file__).resolve().parents[1]/'app/src/main/java/com/altamam/app'
class ClosingChecks(unittest.TestCase):
    def test_T26_restore_audit_identifies_actual_operator(self):
        text=(P/'data/AlTamamRepository.kt').read_text()
        self.assertIn('insertAuditLog(db, "استعادة نسخة احتياطية", actor,',text)
    def test_T06_T26_sensitive_reads_verify_actor_in_snapshot(self):
        text=(P/'data/AlTamamRepository.kt').read_text()
        for name,next_name in [('listUsers','createUser'),('listAuditLogs','createEncryptedBackup')]:
            body=text.split('override fun '+name+'(',1)[1].split('override fun '+next_name+'(',1)[0]
            self.assertIn('db.beginTransaction()',body)
            self.assertGreaterEqual(body.count('verifyTransactionActor(db, actor)'),2)
            self.assertIn('db.endTransaction()',body)
    def test_T30_no_raw_exception_display_on_protected_screens(self):
        import re
        for f in (P/'ui').glob('*.kt'):
            if f.name=='ExcelImportActivity.kt': continue  # explicitly typed Excel/domain errors
            self.assertIsNone(re.search(r'\b(?:e|it)\.message\b',f.read_text()),f.name)
        self.assertIsNone(re.search(r'\b(?:e|it)\.message\b',(P/'util/UiHelper.kt').read_text()))
    def test_T06_screen_permission_uses_domain_error(self):
        text=(P/'ui/BaseAuthActivity.kt').read_text()
        self.assertIn('screenAccessError(current)?.let { throw DomainException(it) }',text)
    def test_T27_restore_operator_audit_assertion(self):
        # The Kotlin runner is a separately executed Android test, not a host pass.
        source=Path(__file__).resolve().parents[1]/'app/src/androidTest/java/com/altamam/app/RepositoryAttendanceChecks.kt'
        self.assertIn('restoreAudit.actorUserId == restoreActor.id',source.read_text())
    def test_T06_T29_manifest_private_screens_and_rtl(self):
        import xml.etree.ElementTree as ET
        manifest=ET.parse(P.parents[3]/'AndroidManifest.xml').getroot()
        ns='{http://schemas.android.com/apk/res/android}'
        app=manifest.find('application')
        self.assertEqual(app.get(ns+'supportsRtl'),'true')
        self.assertEqual(app.get(ns+'allowBackup'),'false')
        for activity in app.findall('activity'):
            if activity.get(ns+'name') != '.ui.LoginActivity':
                self.assertEqual(activity.get(ns+'exported'),'false')
    def test_T27_corrupt_relationship_fixture_wired(self):
        source=Path(__file__).resolve().parents[1]/'app/src/androidTest/java/com/altamam/app/RepositoryAttendanceChecks.kt'
        self.assertIn('repo.restoreEncryptedBackup(badRelations',source.read_text())
if __name__=='__main__': unittest.main()
