"""Local source and fail-closed readiness reporting; no remote operations."""
import json
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / 'server'))
import cloud_readiness_review as readiness


class CloudReadinessReviewTests(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        shutil.copytree(ROOT / 'server', self.root / 'server', ignore=shutil.ignore_patterns('__pycache__'))
        shutil.copytree(ROOT / 'app/src', self.root / 'app/src')
        self.config = self.root / readiness.CONFIG

    def test_reviewed_sources_are_not_production_ready(self):
        result = readiness.review(self.root)
        self.assertTrue(result['source_review_passed'])
        self.assertEqual(result['verified_schema_count'], 11)
        self.assertEqual(result['verified_fixture_count'], 11)
        self.assertFalse(result['cloud_ready'])
        self.assertFalse(result['deployment_authorized'])
        self.assertEqual(len({x['id'] for x in result['open_requirements']}), 10)

    def test_schema_drift_blocks_source_review(self):
        (self.root / 'server/schema.sql').write_text('changed')
        result = readiness.review(self.root)
        self.assertFalse(result['source_review_passed'])
        self.assertFalse(result['schema_integrity_passed'])
        self.assertEqual(result['verified_schema_count'], 0)
        self.assertFalse(result['cloud_ready'])

    def test_config_changes_block_without_echoing_values(self):
        original = self.config.read_text()
        for before, after in [('"LOCAL_SQLITE"', '"CLOUD"'),
                              ('PROJECT_REF = ""', 'PROJECT_REF = "private-example"'),
                              ('PUBLISHABLE_KEY = ""', 'PUBLISHABLE_KEY = "private-example"')]:
            with self.subTest(before=before):
                self.config.write_text(original.replace(before, after))
                result = readiness.review(self.root)
                self.assertFalse(result['local_source_isolation_passed'])
                self.assertFalse(result['source_review_passed'])
                self.assertNotIn('private-example', json.dumps(result))

    def test_variant_manifest_internet_permission_blocks(self):
        variant = self.root / 'app/src/debug/AndroidManifest.xml'
        variant.parent.mkdir(exist_ok=True)
        variant.write_text('<manifest xmlns:android="http://schemas.android.com/apk/res/android"><uses-permission-sdk-23 android:name="android.permission.INTERNET"/></manifest>')
        self.assertFalse(readiness.review(self.root)['local_source_isolation_passed'])

    def test_pilot_manifest_exact_contract_and_tampering(self):
        path = self.root / readiness.PILOT_MANIFEST
        original = path.read_text()
        self.assertTrue(readiness.reviewed_pilot_manifest(path))
        for before, after in (
            ('android.permission.INTERNET', 'android.permission.CAMERA'),
            ('android:usesCleartextTraffic="false"', 'android:usesCleartextTraffic="true"'),
            ('android:allowBackup="false"', 'android:allowBackup="true"'),
            ('android.app.Application', '.AlTamamApp'),
            ('.pilot.CloudPilotActivity', '.ui.LoginActivity'),
            ('tools:node="remove"', 'tools:node="merge"'),
            ('</application>', '<activity android:name=".Other" android:exported="true" /></application>'),
            ('</manifest>', '<uses-permission android:name="android.permission.CAMERA" /></manifest>'),
        ):
            with self.subTest(before=before):
                path.write_text(original.replace(before, after, 1))
                self.assertFalse(readiness.local_isolation(self.root))
        path.write_text(original)
        self.assertTrue(readiness.local_isolation(self.root))
        self.assertFalse(readiness.review(self.root)['deployment_authorized'])

    def test_pilot_permission_does_not_authorize_other_variant(self):
        source = self.root / readiness.PILOT_MANIFEST
        path = self.root / 'app/src/release/AndroidManifest.xml'
        path.parent.mkdir(exist_ok=True)
        path.write_bytes(source.read_bytes())
        self.assertFalse(readiness.local_isolation(self.root))

    def test_connectivity_permission_only_allowed_in_exact_pilot_overlay(self):
        path = self.root / readiness.PILOT_MANIFEST
        original = path.read_text()
        path.write_text(original.replace('    <uses-permission android:name="android.permission.ACCESS_NETWORK_STATE" />\n', ''))
        self.assertFalse(readiness.local_isolation(self.root))
        path.write_text(original)
        variant = self.root / 'app/src/debug/AndroidManifest.xml'
        variant.parent.mkdir(exist_ok=True)
        variant.write_text('<manifest xmlns:android="http://schemas.android.com/apk/res/android"><uses-permission android:name="android.permission.ACCESS_NETWORK_STATE"/></manifest>')
        self.assertFalse(readiness.local_isolation(self.root))

    def test_missing_or_malformed_manifest_blocks(self):
        path = self.root / 'app/src/main/AndroidManifest.xml'
        path.write_text('<bad')
        self.assertFalse(readiness.local_isolation(self.root))
        path.unlink()
        self.assertFalse(readiness.local_isolation(self.root))

    def test_adapter_wiring_blocks_local_review(self):
        path = self.root / readiness.CODE / 'NewCloudRoute.kt'
        path.write_text('val adapter: CloudAuthAdapter? = null')
        self.assertFalse(readiness.review(self.root)['local_source_isolation_passed'])

    def test_cli_distinguishes_review_from_readiness_and_rejects_apply(self):
        cmd = [sys.executable, str(self.root / 'server/cloud_readiness_review.py')]
        report = subprocess.run(cmd, capture_output=True, text=True, check=True)
        self.assertFalse(json.loads(report.stdout)['cloud_ready'])
        blocked = subprocess.run(cmd + ['--require-ready'], capture_output=True, text=True)
        self.assertEqual(blocked.returncode, 3)
        self.assertFalse(json.loads(blocked.stdout)['deployment_authorized'])
        apply = subprocess.run(cmd + ['--apply'], capture_output=True, text=True)
        self.assertEqual(apply.returncode, 2)
        self.assertFalse(apply.stdout)
        (self.root / 'server/schema.sql').unlink()
        failed = subprocess.run(cmd, capture_output=True, text=True)
        self.assertEqual(failed.returncode, 1)


if __name__ == '__main__':
    unittest.main()
