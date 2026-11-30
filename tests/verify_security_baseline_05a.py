"""Source-level security controls, not an Android runtime penetration test."""
from pathlib import Path
import unittest
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[1]
APP = ROOT / 'app/src/main'
SRC = APP / 'java/com/altamam/app'
A = '{http://schemas.android.com/apk/res/android}'

class SecurityBaseline05A(unittest.TestCase):
    def test_component_exposure(self):
        root = ET.parse(APP / 'AndroidManifest.xml').getroot()
        app = root.find('application')
        self.assertIsNotNone(app)
        self.assertEqual([x.attrib[A+'name'] for x in app.findall('activity') if x.attrib.get(A+'exported') == 'true'], ['.ui.LoginActivity'])
        for x in app.findall('activity') + app.findall('receiver'):
            self.assertIn(x.attrib.get(A+'exported'), ('true','false'))
        for x in app.findall('receiver'):
            self.assertEqual(x.attrib[A+'exported'], 'false')
        for x in app.findall('service'):
            if x.attrib.get(A+'exported') == 'true':
                self.assertEqual(x.attrib[A+'permission'], 'android.permission.BIND_JOB_SERVICE')

    def test_no_cloud_or_cleartext_in_local_manifest(self):
        root = ET.parse(APP / 'AndroidManifest.xml').getroot()
        app = root.find('application')
        self.assertEqual(app.attrib[A+'usesCleartextTraffic'], 'false')
        self.assertNotIn('android.permission.INTERNET', [e.attrib[A+'name'] for e in root.findall('uses-permission')])

    def test_system_backup_exclusions(self):
        app = ET.parse(APP / 'AndroidManifest.xml').getroot().find('application')
        self.assertEqual(app.attrib[A+'allowBackup'], 'false')
        for attr, file in [('fullBackupContent','backup_rules'),('dataExtractionRules','data_extraction_rules')]:
            self.assertEqual(app.attrib[A+attr], '@xml/'+file)
        domains = {'root','file','database','sharedpref','external','device_root','device_file','device_database','device_sharedpref'}
        full = ET.parse(APP / 'res/xml/backup_rules.xml').getroot()
        modern = ET.parse(APP / 'res/xml/data_extraction_rules.xml').getroot()
        for rules in [full, modern.find('cloud-backup'), modern.find('device-transfer')]:
            self.assertTrue(domains <= {e.attrib['domain'] for e in rules.findall('exclude') if e.attrib['path'] == '.'})

    def test_no_production_signing_material_in_tree(self):
        self.assertFalse((ROOT/'release.properties').exists())
        for p in ROOT.rglob('*'):
            if p.is_file():
                self.assertNotIn(p.suffix.lower(), {'.jks','.keystore','.p12','.pfx'}, str(p.relative_to(ROOT)))

    def test_sensitive_window_and_error_boundary(self):
        for p in ['ui/LoginActivity.kt','ui/BaseAuthActivity.kt']:
            self.assertIn('FLAG_SECURE', (SRC/p).read_text())
        boundary = (SRC/'model/UserFacingErrors.kt').read_text()
        self.assertIn('error is DomainException', boundary)
        self.assertIn('else fallback', boundary)

if __name__ == '__main__':
    unittest.main()
