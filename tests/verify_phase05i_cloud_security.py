import pathlib
import unittest
import xml.etree.ElementTree as ET

ROOT = pathlib.Path(__file__).resolve().parents[1]
APP = ROOT / 'app/src/main'
CODE = APP / 'java/com/altamam/app'

class CloudSecurityPreparation(unittest.TestCase):
    def test_no_network_permission(self):
        manifest = ET.parse(APP / 'AndroidManifest.xml').getroot()
        key = '{http://schemas.android.com/apk/res/android}name'
        self.assertNotIn('android.permission.INTERNET', [x.get(key) for x in manifest.findall('uses-permission')])
        self.assertEqual(manifest.find('application').get('{http://schemas.android.com/apk/res/android}usesCleartextTraffic'), 'false')

    def test_no_cloud_dependency(self):
        gradle = (ROOT / 'app/build.gradle.kts').read_text()
        self.assertNotIn('io.github.jan-tennert.supabase', gradle)
        self.assertNotIn('io.ktor', gradle)

    def test_preflight_not_activated(self):
        for path in CODE.rglob('*.kt'):
            if path.name not in ('CloudProvisioningPolicy.kt', 'CloudSessionPreflight.kt', 'CloudAuthAdapter.kt', 'MigrationAdministrativeReview.kt'):
                self.assertNotIn('CloudProvisioningPolicy', path.read_text(), str(path))

        review = CODE / 'data/local/MigrationAdministrativeReview.kt'
        self.assertEqual(review.read_text().count('CloudProvisioningPolicy.candidateEmail('), 1)
        self.assertNotIn('CloudServerConfig', review.read_text())

    def test_session_preflight_remains_disconnected(self):
        source = CODE / "security/CloudSessionPreflight.kt"
        self.assertTrue(source.is_file())
        for path in CODE.rglob("*.kt"):
            if path != source and path.name != "CloudAuthAdapter.kt":
                for name in ("CloudSessionPreflight", "CloudRefreshGuard"):
                    self.assertNotIn(name, path.read_text(), str(path))
        for name in ("android.util.Log", "SharedPreferences", "HttpsURLConnection"):
            self.assertNotIn(name, source.read_text())

    def test_transport_remains_disconnected(self):
        transport = CODE / 'security/CloudAuthTransport.kt'
        self.assertTrue(transport.is_file())
        for path in CODE.rglob('*.kt'):
            if path != transport and path.name != "CloudAuthAdapter.kt":
                self.assertNotIn('CloudAuthTransport', path.read_text(), str(path))
        code = transport.read_text()
        self.assertIn('conn.instanceFollowRedirects = false', code)
        self.assertIn('conn.useCaches = false', code)
        self.assertNotIn('setDefaultHostnameVerifier', code)
        self.assertNotIn('setDefaultSSLSocketFactory', code)
        self.assertNotIn('android.util.Log', code)

    def test_prelink_hold_no_production_connection_factory(self):
        code = (CODE / 'security/CloudAuthTransport.kt').read_text()
        self.assertIn('private val openConnection: ((URL) -> HttpsURLConnection)? = null', code)
        self.assertIn('val opener = openConnection ?: return Result.Rejected(Failure.LINK_NOT_APPROVED)', code)
        self.assertLess(code.index('Failure.LINK_NOT_APPROVED'), code.index('val conn = opener(target)'))
        self.assertNotIn('.openConnection(', code)
        adapter = (CODE / 'security/CloudAuthAdapter.kt').read_text()
        self.assertIn('CloudAuthTransport()::execute', adapter)

    def test_network_permission_absent_in_all_source_manifests(self):
        import sys
        sys.path.insert(0, str(ROOT / 'server'))
        from cloud_readiness_review import reviewed_pilot_manifest
        key = '{http://schemas.android.com/apk/res/android}name'
        pilot = ROOT / 'app/src/cloudPilot/AndroidManifest.xml'
        self.assertTrue(pilot.is_file() and not pilot.is_symlink())
        for manifest in (ROOT / 'app/src').rglob('AndroidManifest.xml'):
            self.assertFalse(manifest.is_symlink(), str(manifest))
            if manifest == pilot:
                self.assertTrue(reviewed_pilot_manifest(manifest), str(manifest))
                continue
            root = ET.parse(manifest).getroot()
            for node in root.iter():
                if node.tag.rsplit('}', 1)[-1].startswith('uses-permission'):
                    self.assertNotEqual(node.get(key), 'android.permission.INTERNET', str(manifest))

    def test_adapter_not_activated(self):
        adapter = CODE / 'security/CloudAuthAdapter.kt'
        self.assertTrue(adapter.is_file())
        for path in CODE.rglob('*.kt'):
            if path != adapter:
                self.assertNotIn('CloudAuthAdapter', path.read_text(), str(path))
        for forbidden in ('SharedPreferences', 'android.util.Log', 'user_metadata', 'service_role'):
            self.assertNotIn(forbidden, adapter.read_text())
        self.assertIn('CloudSessionPreflight.matchesCurrentUser', adapter.read_text())

    def test_local_settings_gate(self):
        repo = (CODE / 'data/AlTamamRepository.kt').read_text()
        model = (CODE / 'model/Models.kt').read_text().split('data class AppSettings(', 1)[1].split('class DomainException', 1)[0]
        preferences = (CODE / 'security/SecurityUtils.kt').read_text()
        config = (CODE / 'security/CloudProvisioningPolicy.kt').read_text()
        for field in ('supabaseUrl', 'supabaseAnonKey', 'dataSourceMode'):
            self.assertNotIn(field, model)
        for key in ('KEY_SUPABASE_URL', 'KEY_SUPABASE_KEY', 'KEY_DS_MODE'):
            self.assertNotIn('prefs.getString(' + key, preferences)
            self.assertNotIn('.putString(' + key, preferences)
            self.assertIn('.remove(' + key + ')', preferences)
        self.assertIn('CloudServerConfig.DATA_SOURCE_MODE', repo)
        self.assertIn('const val DATA_SOURCE_MODE = "LOCAL_SQLITE"', config)
        self.assertIn('private const val PROJECT_REF = ""', config)
        self.assertIn('private const val PUBLISHABLE_KEY = ""', config)

    def test_preflight_in_host_runner(self):
        runner = (ROOT / 'tests/run_f_phase_checks.sh').read_text()
        self.assertIn('"$D"/security/*.kt', runner)
        self.assertIn('tests/verify_*.kt', runner)
        self.assertNotIn('verify_cloud_provisioning', runner)

if __name__ == '__main__': unittest.main()
