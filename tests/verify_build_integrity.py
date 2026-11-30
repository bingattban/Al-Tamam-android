"""Adversarial regression tests for the build preflight and APK manifest gate."""
from pathlib import Path
import shutil
import tempfile
import unittest

from check_build_integrity import local_apk_permissions, verify_wrapper

ROOT = Path(__file__).resolve().parents[1]
VALID = "package: com.altamam.app.acceptance\nuses-permission: name='android.permission.RECEIVE_BOOT_COMPLETED'\n"


class BuildIntegrityChecks(unittest.TestCase):
    def test_official_wrapper_inputs(self):
        self.assertTrue(verify_wrapper(ROOT))

    def test_mutated_wrapper_is_rejected(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            shutil.copytree(ROOT / 'gradle/wrapper', root / 'gradle/wrapper')
            jar = root / 'gradle/wrapper/gradle-wrapper.jar'
            data = jar.read_bytes()
            jar.write_bytes(bytes([data[0] ^ 1]) + data[1:])
            self.assertFalse(verify_wrapper(root))
            jar.unlink()
            jar.symlink_to(ROOT / 'gradle/wrapper/gradle-wrapper.jar')
            self.assertFalse(verify_wrapper(root))
            jar.unlink()
            self.assertFalse(verify_wrapper(root))

    def test_modified_or_ambiguous_properties_are_rejected(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            shutil.copytree(ROOT / 'gradle/wrapper', root / 'gradle/wrapper')
            props = root / 'gradle/wrapper/gradle-wrapper.properties'
            original = props.read_text()
            for changed in (original.replace('services.gradle.org', 'example.invalid'),
                            original + 'distributionUrl=https://example.invalid/test.zip\n',
                            original.replace('distributionSha256Sum=', '#distributionSha256Sum='),
                            original.replace('wrapper/dists', '../elsewhere'),
                            original + 'distributionSha256Sum=bad\n'):
                with self.subTest(change=len(changed)):
                    props.write_text(changed)
                    self.assertFalse(verify_wrapper(root))
            props.write_text(original)
            self.assertTrue(verify_wrapper(root))

    def test_packaged_permissions_are_checked(self):
        self.assertTrue(local_apk_permissions(VALID))
        self.assertTrue(local_apk_permissions(VALID + "uses-permission: name='android.permission.FOREGROUND_SERVICE'\n"))
        for report in ('', VALID.replace('.acceptance', ''), VALID.splitlines()[0],
                       VALID + "uses-permission: name='android.permission.INTERNET'\n",
                       VALID + "uses-permission-sdk-23: name='android.permission.INTERNET'\n",
                       VALID + 'uses-permission: unreadable\n', VALID + VALID):
            self.assertFalse(local_apk_permissions(report))

    def test_integrity_gates_precede_execution(self):
        build = (ROOT / 'tests/run_android_build_checks.sh').read_text()
        ci = (ROOT / 'tests/run_android_ci.sh').read_text()
        self.assertLess(build.index('python3 tests/check_build_integrity.py wrapper'), build.index('run toolchain --version'))
        self.assertLess(ci.index('python3 tests/check_build_integrity.py local-apk'), ci.index('adb install "$app"'))
        self.assertLess(ci.index('dump permissions "$app"'), ci.index('python3 tests/check_build_integrity.py local-apk'))
