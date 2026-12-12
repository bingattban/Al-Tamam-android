"""Offline tests for the separate physical Android acceptance safety boundary."""
from pathlib import Path
import subprocess
import sys
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parent))
import run_physical_android_acceptance as physical


class PhysicalGuardTests(unittest.TestCase):
    def setUp(self):
        self.row = 'PHONE123 device usb:1-2 product:test transport_id:7'
        self.packages = {'com.altamam.app', 'com.android.settings'}
        self.qemu = '0'
        self.user = '0'
        self.calls = []

    def run_command(self, args, timeout=30):
        self.calls.append(args)
        if args == ['/sdk/adb', 'devices', '-l']:
            return 'List of devices attached\n' + self.row + '\n'
        self.assertEqual(args[:3], ['/sdk/adb', '-t', '7'])
        cmd = args[3:]
        if cmd == ['get-state']:
            return 'device\n'
        if cmd[:2] == ['shell', 'getprop']:
            return ('1' if cmd[2] == 'sys.boot_completed' else self.qemu) + '\n'
        if cmd == ['shell', 'am', 'get-current-user']:
            return self.user + '\n'
        if cmd == ['shell', 'pm', 'list', 'packages', '-u', '--user', '0']:
            return ''.join('package:' + p + '\n' for p in sorted(self.packages))
        if cmd == ['install', '--user', '0', '/private/app.apk']:
            self.packages.add(physical.APP)
            return 'Success\n'
        if cmd == ['install', '--user', '0', '-t', '/private/test.apk']:
            self.packages.add(physical.TEST)
            return 'Success\n'
        if cmd == ['shell', 'am', 'instrument', '-w', '-r', '--user', '0', physical.RUNNER]:
            return 'synthetic output'
        self.fail('unexpected command')

    def device(self, serial='PHONE123'):
        return physical.Device('/sdk/adb', serial, run=self.run_command)

    def test_current_production_package_is_left_alone(self):
        d = self.device()
        d.check(set())
        d.install(Path('/private/app.apk'), set())
        d.install(Path('/private/test.apk'), {physical.APP}, test=True)
        self.assertEqual(d.instrument(), 'synthetic output')
        self.assertIn('com.altamam.app', self.packages)
        self.assertFalse(any('uninstall' in c or 'clear' in c or '-r' in c
                             for c in self.calls if 'install' in c))

    def test_non_usb_and_unauthorized_and_duplicate_transport_rejected(self):
        for row in ('PHONE123 device transport_id:7',
                    'PHONE123 unauthorized usb:1-2 transport_id:7',
                    'PHONE123 device usb:1-2 transport_id:7 transport_id:8',
                    self.row + '\n' + self.row):
            with self.subTest(row=row):
                self.row = row
                with self.assertRaises(ValueError):
                    self.device()

    def test_emulator_and_shell_like_serial_rejected_before_adb(self):
        for serial in ('emulator-5554', '10.0.0.1:5555', 'PHONE;command'):
            with self.subTest(serial=serial), self.assertRaises(ValueError):
                self.device(serial)
        self.assertEqual(self.calls, [])

    def test_device_properties_and_nonprimary_user_rejected(self):
        self.qemu = '1'
        with self.assertRaises(ValueError):
            self.device().check(set())
        self.qemu = '0'
        self.user = '10'
        with self.assertRaises(ValueError):
            self.device().check(set())

    def test_existing_acceptance_packages_refuse_install(self):
        for pkg in (physical.APP, physical.TEST):
            with self.subTest(pkg=pkg):
                self.packages.add(pkg)
                with self.assertRaises(ValueError):
                    self.device().install(Path('/private/app.apk'), set())
                self.packages.remove(pkg)
        self.assertFalse(any('install' in c for c in self.calls))

    def test_changed_transport_rejected_before_action(self):
        d = self.device()
        self.row = self.row.replace('transport_id:7', 'transport_id:8')
        with self.assertRaises(ValueError):
            d.call('shell', 'am', 'force-stop', '--user', '0', physical.APP)
        self.assertFalse(any('force-stop' in c for c in self.calls))

    def test_manifest_wrong_target_shared_uid_and_internet_rejected(self):
        app = physical.APP
        test = physical.TEST
        good_xml = ('E: manifest (line=1)\n  E: instrumentation (line=2)\n'
                    '    A: android:name(0x01010003)="com.altamam.app.FoundationInstrumentation"\n'
                    '    A: android:targetPackage(0x01010021)="' + app + '"\n')
        badging = "package: name='" + test + "' versionCode='1'\n"
        perms = 'package: ' + test + '\n'
        sdk, root = Path('/sdk'), Path('/source')
        with patch.object(physical, 'command', side_effect=[badging, good_xml, perms]):
            self.assertEqual(physical.verify_manifest(sdk, root, 'test.apk', test, test=True), perms)
        for xml, permissions in (
                (good_xml.replace('"' + app + '"', '"com.altamam.app"'), perms),
                (good_xml + 'A: android:sharedUserId="shared"\n', perms),
                (good_xml, perms + "uses-permission: name='android.permission.INTERNET'\n")):
            with self.subTest(xml=xml, permissions=permissions):
                with patch.object(physical, 'command', side_effect=[badging, xml, permissions]):
                    with self.assertRaises(ValueError):
                        physical.verify_manifest(sdk, root, 'test.apk', test, test=True)


if __name__ == '__main__':
    unittest.main()
