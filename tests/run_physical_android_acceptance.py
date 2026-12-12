#!/usr/bin/env python3
"""Opt-in physical USB acceptance on a trusted Linux SDK host.

Installs only two fresh, offline acceptance packages. No uninstall, replace,
clear, reboot, production package commands, or collection of device identity.
Not independently verified evidence or authority to close a phase.
"""
import argparse
import os
from pathlib import Path
import re
import subprocess
import tempfile

from acceptance_source_evidence import source_inventory
from check_build_integrity import local_apk_permissions
from check_instrumentation_result import accepted
from review_local_acceptance_evidence import (
    APK_PATHS, apk_digest, check_apk_tools, restart_logs_pass,
)

ROOT = Path(__file__).resolve().parents[1]
APP = 'com.altamam.app.acceptance'
TEST = APP + '.test'
RUNNER = TEST + '/com.altamam.app.FoundationInstrumentation'


def require(ok):
    if not ok:
        raise ValueError('physical acceptance guard rejected')


def command(args, timeout=30):
    return subprocess.run(args, check=True, capture_output=True,
                          text=True, timeout=timeout).stdout


class Device:
    def __init__(self, adb, serial, run=command):
        require(bool(re.fullmatch(r'[A-Za-z0-9_-]{1,128}', serial))
                and not serial.startswith('emulator-'))
        self.adb, self.serial, self.run = str(adb), serial, run
        self.transport = self.find_transport()

    def find_transport(self):
        lines = self.run([self.adb, 'devices', '-l']).splitlines()
        matches = [line.split() for line in lines
                   if line.split() and line.split()[0] == self.serial]
        require(len(matches) == 1)
        row = matches[0]
        require(len(row) >= 3 and row[1] == 'device')
        require(sum(s.startswith('usb:') and len(s)>4 for s in row[2:]) == 1)
        ids = [s.removeprefix('transport_id:') for s in row[2:]
               if s.startswith('transport_id:')]
        require(len(ids) == 1 and bool(re.fullmatch(r'[1-9][0-9]*', ids[0])))
        return ids[0]

    def call(self, *args, timeout=30):
        require(self.find_transport() == self.transport)
        return self.run([self.adb, '-t', self.transport, *args], timeout=timeout)

    def check(self, expected):
        require(self.call('get-state').strip() == 'device')
        # Android physical devices normally return empty or 0 for these properties.
        for prop in ('ro.kernel.qemu', 'ro.boot.qemu'):
            require(self.call('shell', 'getprop', prop).strip() in ('', '0'))
        require(self.call('shell', 'getprop', 'sys.boot_completed').strip() == '1')
        require(self.call('shell', 'am', 'get-current-user').strip() == '0')
        packages = self.call('shell', 'pm', 'list', 'packages', '-u', '--user', '0')
        lines = packages.splitlines()
        require(bool(lines) and all(re.fullmatch(r'package:[A-Za-z0-9_.]+', s)
                                    for s in lines))
        present = {s.removeprefix('package:') for s in lines} & {APP, TEST}
        require(present == set(expected))

    def install(self, path, expected, *, test=False):
        self.check(expected)
        args = ['install', '--user', '0']
        if test:
            args.append('-t')
        require(self.call(*args, str(path), timeout=180).strip() == 'Success')
        self.check(set(expected) | {TEST if test else APP})

    def instrument(self, *args, timeout=600):
        self.check({APP, TEST})
        output = self.call('shell', 'am', 'instrument', '-w', '-r', '--user', '0',
                           *args, RUNNER, timeout=timeout)
        self.check({APP, TEST})
        return output


def verify_manifest(sdk, root, path, package, *, test=False):
    aapt = str(sdk / 'build-tools' / '36.0.0' / 'aapt')
    badging = command([aapt, 'dump', 'badging', str(root / path)])
    names = re.findall(r"^package: name='([^']+)'", badging, re.MULTILINE)
    require(names == [package])
    xml = command([aapt, 'dump', 'xmltree', str(root / path), 'AndroidManifest.xml'])
    require('E: manifest ' in xml and not re.search(r'\bsharedUserId\b', xml))
    # Check the test runner and its target in the actual merged manifest.
    if test:
        require(len(re.findall(r'^\s*E: instrumentation\b', xml, re.MULTILINE)) == 1)
        targets = re.findall(r'android:targetPackage[^=\n]*="([^"]+)"', xml)
        names = re.findall(r'android:name[^=\n]*="([^"]+)"', xml)
        require(targets == [APP] and 'com.altamam.app.FoundationInstrumentation' in names)
    else:
        require(not re.search(r'^\s*E: instrumentation\b', xml, re.MULTILINE))
    perms = command([aapt, 'dump', 'permissions', str(root / path)])
    require(local_apk_permissions(perms, test_apk=test))
    return perms


def run_acceptance(device, sdk, root, out, offline):
    manifest = source_inventory(root)
    (out / 'source.json').write_bytes(manifest)
    device.check(set())
    require(not os.path.lexists(root / 'release.properties'))
    args = ['bash', str(root / 'tests/run_android_build_checks.sh'), 'debug']
    if offline:
        args.append('--offline')
    with (out / 'build.log').open('x', encoding='utf-8') as f:
        subprocess.run(args, cwd=root, stdout=f, stderr=subprocess.STDOUT,
                       check=True, timeout=3600)
    digests = [apk_digest(root, path) for path in APK_PATHS]
    check_apk_tools(root, sdk)
    for i, (path, pkg, name) in enumerate(zip(
            APK_PATHS, (APP, TEST), ('permissions.txt', 'test-permissions.txt'))):
        (out / name).write_text(verify_manifest(sdk, root, path, pkg, test=bool(i)),
                                encoding='utf-8')
    require(source_inventory(root) == manifest)
    require([apk_digest(root, p) for p in APK_PATHS] == digests)
    (out / 'SHA256SUMS.txt').write_text(
        ''.join(d + '  ' + p + '\n' for d, p in zip(digests, APK_PATHS)),
        encoding='ascii')
    device.install(root / APK_PATHS[0], set())
    require([apk_digest(root, p) for p in APK_PATHS] == digests)
    device.install(root / APK_PATHS[1], {APP}, test=True)
    require([apk_digest(root, p) for p in APK_PATHS] == digests)
    full = device.instrument()
    (out / 'instrumentation.log').write_text(full, encoding='utf-8')
    require(accepted(full))
    prep = device.instrument('-e', 'acceptance_restart_phase', 'prepare', timeout=90)
    (out / 'restart-prepare.log').write_text(prep, encoding='utf-8')
    # The same strict parser is used for both logs; validate prepare before stop.
    require(restart_logs_pass(prep, 'PASS_RESTART: verify\nINSTRUMENTATION_CODE: -1\n'))
    device.check({APP, TEST})
    device.call('shell', 'am', 'force-stop', '--user', '0', APP)
    require(device.call('shell', 'pidof ' + APP + ' || true').strip() == '')
    device.check({APP, TEST})
    verify = device.instrument('-e', 'acceptance_restart_phase', 'verify', timeout=90)
    (out / 'restart-verify.log').write_text(verify, encoding='utf-8')
    require(restart_logs_pass(prep, verify))
    require(source_inventory(root) == manifest)
    require([apk_digest(root, p) for p in APK_PATHS] == digests)
    (out / 'physical-device.txt').write_text(
        'PHYSICAL_USB_GUARDS_PASSED; UNSIGNED; INDEPENDENT_REVIEW_REQUIRED\n', encoding='ascii')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--serial', required=True)
    parser.add_argument('--confirm-isolated-physical-test', action='store_true', required=True)
    parser.add_argument('--offline', action='store_true')
    args = parser.parse_args()
    os.umask(0o077)
    out = Path(tempfile.mkdtemp(prefix='altamam-physical-acceptance.'))
    print('Private evidence directory:', out, flush=True)
    rc = 1
    try:
        sdk = Path(os.environ.get('ANDROID_HOME') or os.environ.get('ANDROID_SDK_ROOT') or '')
        require(sdk.is_absolute() and (sdk / 'platform-tools/adb').is_file())
        device = Device(sdk / 'platform-tools/adb', args.serial)
        run_acceptance(device, sdk, ROOT, out, args.offline)
        rc = 0
    except (OSError, ValueError, subprocess.SubprocessError, KeyboardInterrupt):
        print('REJECT: physical acceptance incomplete; inspect private evidence locally')
    finally:
        (out / 'exit-code.txt').write_text(str(rc) + '\n', encoding='ascii')
    if rc == 0:
        print('PASS: isolated physical acceptance; independent review required; no phase closure')
    return rc


if __name__ == '__main__':
    raise SystemExit(main())
