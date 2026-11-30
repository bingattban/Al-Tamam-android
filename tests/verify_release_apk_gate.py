"""Exercise the APK policy and CLI with synthetic artifacts, not an Android build."""
import hashlib
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
import xml.etree.ElementTree as ET
import zipfile
from check_release_apk import A, PACKAGE, DYNAMIC_RECEIVER_PERMISSION, REQUIRED_ACTIVITIES, manifest_errors

ROOT = Path(__file__).resolve().parents[1]
SCRIPT = ROOT / 'tests/check_release_apk.py'


def fixture():
    root = ET.parse(ROOT / 'app/src/main/AndroidManifest.xml').getroot()
    root.set('package', PACKAGE)
    ET.SubElement(root, 'uses-sdk', {A+'minSdkVersion': '29', A+'targetSdkVersion': '36'})
    root.find('application/provider').set(A+'authorities', PACKAGE+'.attendance.camera')
    return root


class ReleaseApkGate(unittest.TestCase):
    def assert_rejected(self, root, message):
        self.assertTrue(any(message in e for e in manifest_errors(ET.tostring(root))))

    def test_source_contract_and_protected_library_receiver(self):
        root = fixture()
        ET.SubElement(root.find('application'), 'receiver', {A+'name': 'androidx.profileinstaller.ProfileInstallReceiver',
                      A+'exported': 'true', A+'permission': 'android.permission.DUMP'})
        self.assertEqual(manifest_errors(ET.tostring(root)), [])

    def test_network_permission_from_library_is_rejected(self):
        root = fixture()
        ET.SubElement(root, 'uses-permission-sdk-23', {A+'name': 'android.permission.INTERNET'})
        self.assert_rejected(root, 'Forbidden local Release permission')

    def test_debug_and_acceptance_package_rejected(self):
        root = fixture()
        root.set('package', PACKAGE+'.acceptance')
        root.find('application').set(A+'debuggable', 'true')
        self.assert_rejected(root, 'Unexpected application ID')
        self.assert_rejected(root, 'debuggable')

    def test_backup_and_cleartext_rejected(self):
        root = fixture()
        root.find('application').set(A+'allowBackup', 'true')
        root.find('application').attrib.pop(A+'usesCleartextTraffic')
        self.assert_rejected(root, 'allowBackup')
        self.assert_rejected(root, 'usesCleartextTraffic')

    def test_unexpected_export_and_missing_service_permission(self):
        root = fixture()
        root.find('application/service').attrib.pop(A+'permission')
        root.find('application/activity[@'+A+'name=".ui.MainActivity"]').set(A+'exported', 'true')
        self.assert_rejected(root, 'Unexpected component permission')
        self.assert_rejected(root, 'Unexpected exported component')

    def test_implicit_export_and_provider_authority(self):
        root = fixture()
        root.find('application/receiver').attrib.pop(A+'exported')
        root.find('application/provider').set(A+'authorities', 'wrong')
        self.assert_rejected(root, 'explicit exported flag')
        self.assert_rejected(root, 'Unsafe camera FileProvider')

    def test_sdk_and_instrumentation_rejected(self):
        root = fixture()
        root.find('uses-sdk').set(A+'minSdkVersion', '28')
        ET.SubElement(root, 'instrumentation')
        self.assert_rejected(root, 'Unexpected minSdk/targetSdk')
        self.assert_rejected(root, 'Instrumentation')

    def test_required_activity_inventory_matches_source(self):
        names = {node.get(A+'name').rsplit('.', 1)[-1] for node in fixture().findall('application/activity')}
        self.assertEqual(REQUIRED_ACTIVITIES, names)

    def test_unreviewed_permission_is_rejected(self):
        root = fixture()
        ET.SubElement(root, 'uses-permission', {A+'name': 'android.permission.READ_CONTACTS'})
        self.assert_rejected(root, 'Unreviewed local Release permission')

    def test_androidx_signature_permission_is_permitted(self):
        root = fixture()
        ET.SubElement(root, 'uses-permission', {A+'name': DYNAMIC_RECEIVER_PERMISSION})
        declared = ET.SubElement(root, 'permission', {A+'name': DYNAMIC_RECEIVER_PERMISSION, A+'protectionLevel': 'signature'})
        self.assertEqual(manifest_errors(ET.tostring(root)), [])
        declared.set(A+'protectionLevel', 'normal')
        self.assert_rejected(root, 'weak declared permission')
        root.remove(declared)
        self.assert_rejected(root, 'Incomplete AndroidX receiver permission declaration')

    def test_missing_internal_screen_is_rejected(self):
        root = fixture()
        app = root.find('application')
        app.remove(app.find('activity[@'+A+'name=".ui.ReportsActivity"]'))
        self.assert_rejected(root, 'Missing required component: '+PACKAGE+'.ui.ReportsActivity')

    def test_disabled_screen_is_rejected(self):
        root = fixture()
        root.find('application/activity[@'+A+'name=".ui.ReminderNotesActivity"]').set(A+'enabled', 'false')
        self.assert_rejected(root, 'Required component disabled')

    def test_application_class_and_shared_uid_and_boot(self):
        root = fixture()
        root.find('application').set(A+'name', '.Unexpected')
        root.set(A+'sharedUserId', 'other')
        root.remove(root.find('uses-permission'))
        for message in ('Unexpected application class', 'Unexpected shared user ID', 'Missing boot permission'):
            self.assert_rejected(root, message)

    def test_cli_pass_and_fail_on_synthetic_artifact(self):
        with tempfile.TemporaryDirectory() as tmp:
            p = Path(tmp)
            apk = p/'app.apk'
            with zipfile.ZipFile(apk, 'w') as archive:
                for name in ('AndroidManifest.xml', 'classes.dex', 'resources.arsc'):
                    archive.writestr(name, b'test fixture only')
            manifest = p/'manifest.xml'
            manifest.write_bytes(ET.tostring(fixture()))
            analyzer = p/'apkanalyzer'
            analyzer.write_text('#!/bin/sh\n[ "$1 $2" = "manifest print" ] || exit 9\ncat "$(dirname "$0")/manifest.xml"\n')
            analyzer.chmod(0o700)
            def run():
                return subprocess.run([sys.executable, str(SCRIPT), str(apk), '--apkanalyzer', str(analyzer)],
                                      capture_output=True, text=True, timeout=10)
            result = run()
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertIn(hashlib.sha256(apk.read_bytes()).hexdigest(), result.stdout)
            root = fixture()
            root.find('application').set(A+'testOnly', 'true')
            manifest.write_bytes(ET.tostring(root))
            self.assertNotEqual(run().returncode, 0)
            manifest.write_bytes(ET.tostring(fixture()))
            apk.write_bytes(b'not an apk')
            self.assertNotEqual(run().returncode, 0)

    def test_tool_failure_never_reports_success(self):
        with tempfile.TemporaryDirectory() as tmp:
            apk = Path(tmp)/'app.apk'
            with zipfile.ZipFile(apk, 'w') as archive:
                for name in ('AndroidManifest.xml', 'classes.dex', 'resources.arsc'):
                    archive.writestr(name, b'test fixture only')
            result = subprocess.run([sys.executable, str(SCRIPT), str(apk), '--apkanalyzer', str(Path(tmp)/'missing')],
                                    capture_output=True, text=True, timeout=10)
            self.assertNotEqual(result.returncode, 0)
            self.assertNotIn('PASS:', result.stdout)
