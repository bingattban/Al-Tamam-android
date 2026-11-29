"""Source distribution guard; not a substitute for APK, Lint or dependency audit."""
from pathlib import Path
import re
import unittest
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[1]
APP = ROOT / 'app/src/main'
A = '{http://schemas.android.com/apk/res/android}'


def forbidden_path(path):
    name = path.name.lower()
    return (name in {'release.properties', 'local.properties', '.env', 'google-services.json'}
            or (name.startswith('.env.') and name != '.env.example')
            or path.suffix.lower() in {'.jks', '.keystore', '.p12', '.pfx', '.key', '.pem'})


def secret_pattern(text):
    # Return categories only; never echo a suspected credential into the test log.
    patterns = {
        'private key': r'-----BEGIN (?:[A-Z0-9]+ )*PRIVATE KEY-----',
        'Supabase secret': r'\bsb_secret_[A-Za-z0-9_-]{20,}',
        'legacy JWT literal': r'\beyJ[A-Za-z0-9_-]{12,}\.[A-Za-z0-9_-]{12,}\.[A-Za-z0-9_-]{16,}',
    }
    return [label for label, pattern in patterns.items() if re.search(pattern, text)]


class ReleaseSourceSecurity(unittest.TestCase):
    def test_sensitive_paths_are_ignored(self):
        patterns = set((ROOT / '.gitignore').read_text().splitlines())
        self.assertTrue({'*.jks', '*.keystore', '*.p12', '*.pfx', '*.key', '*.pem',
                         'release.properties', '.env', '.env.*', 'google-services.json'} <= patterns)

    def test_no_private_material_in_source_distribution(self):
        # Excludes local build output; this is for clean source archives, not signed workspaces.
        for p in ROOT.rglob('*'):
            if p.is_file() and not {'.git', '.gradle', 'build', '__pycache__'}.intersection(p.relative_to(ROOT).parts[:-1]):
                self.assertFalse(forbidden_path(p), str(p.relative_to(ROOT)))

    def test_no_known_secret_literals_in_production_source(self):
        for p in APP.rglob('*'):
            if p.is_file() and p.suffix in {'.kt', '.java', '.xml', '.json', '.properties'}:
                self.assertFalse(secret_pattern(p.read_text()), str(p.relative_to(ROOT)))

    def test_detector_recognizes_synthetic_credentials(self):
        self.assertEqual(secret_pattern('-----BEGIN RSA PRIVATE KEY-----'), ['private key'])
        self.assertEqual(secret_pattern('sb_secret_' + 'x'*30), ['Supabase secret'])
        self.assertEqual(secret_pattern('eyJ'+'x'*12+'.'+'y'*12+'.'+'z'*16), ['legacy JWT literal'])
        self.assertFalse(secret_pattern('sb_publishable_' + 'x'*30))
        self.assertTrue(forbidden_path(Path('x.JKS')))
        self.assertFalse(forbidden_path(Path('release.properties.example')))

    def test_excel_xml_declarations_are_rejected_before_root(self):
        source = (APP / 'java/com/altamam/app/util/ExcelHelper.kt').read_text()
        guard = source.split('private fun safeXmlParser(', 1)[1].split('private fun firstWorksheetPath(', 1)[0]
        self.assertLess(guard.index('setFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL, false)'), guard.index('setInput('))
        self.assertIn('parser.eventType != XmlPullParser.DOCDECL', guard)
        self.assertIn('parser.nextToken()', guard)
        self.assertEqual(source.count('Xml.newPullParser()'), 1)
        self.assertEqual(source.count('= safeXmlParser('), 4)

    def test_local_release_manifest_has_no_explicit_debug_or_network(self):
        root = ET.parse(APP / 'AndroidManifest.xml').getroot()
        app = root.find('application')
        self.assertNotEqual(app.get(A+'debuggable'), 'true')
        self.assertEqual(app.get(A+'allowBackup'), 'false')
        self.assertEqual(app.get(A+'usesCleartextTraffic'), 'false')
        self.assertNotIn('android.permission.INTERNET', [p.get(A+'name') for p in root.findall('uses-permission')])

if __name__ == '__main__':
    unittest.main()
