#!/usr/bin/env python3
"""Inspect a real local Release APK, without installing it or accessing signing keys.
Usage: python tests/check_release_apk.py path/to/app-release.apk [--apkanalyzer /path/to/apkanalyzer]
A pass covers archive integrity and the final manifest only, not signing, R8/JNI
runtime compatibility or device acceptance. The SDK tool must be installed.
"""
import argparse
import hashlib
from pathlib import Path
import shutil
import subprocess
import sys
import xml.etree.ElementTree as ET
import zipfile

A = '{http://schemas.android.com/apk/res/android}'
PACKAGE = 'com.altamam.app'
FORBIDDEN_PERMISSIONS = {
    'android.permission.INTERNET', 'android.permission.ACCESS_NETWORK_STATE',
    'android.permission.READ_EXTERNAL_STORAGE', 'android.permission.WRITE_EXTERNAL_STORAGE',
    'android.permission.MANAGE_EXTERNAL_STORAGE', 'android.permission.CAMERA',
    'android.permission.RECORD_AUDIO', 'android.permission.FOREGROUND_SERVICE',
    'android.permission.FOREGROUND_SERVICE_DATA_SYNC',
}
# Fail closed on new permissions introduced by manifest merging. AndroidX Core
# may add its package-scoped signature permission for non-exported receivers.
DYNAMIC_RECEIVER_PERMISSION = PACKAGE + '.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION'
ALLOWED_PERMISSIONS = {'android.permission.RECEIVE_BOOT_COMPLETED', DYNAMIC_RECEIVER_PERMISSION}
REQUIRED_ACTIVITIES = {
    'LoginActivity', 'MainActivity', 'ReminderNotesActivity', 'DailyAttendanceActivity',
    'PersonnelActivity', 'CorrectionActivity', 'StatusesShiftsActivity', 'ExcelImportActivity',
    'ReportsActivity', 'UsersActivity', 'AuditLogActivity', 'CalendarAnalyticsActivity', 'BackupActivity',
}
# System-facing components permitted by the local Release contract. ProfileInstaller
# can be merged by AndroidX; its receiver must retain the system DUMP permission.
EXPORTED = {
    ('activity', PACKAGE + '.ui.LoginActivity'): None,
    ('service', PACKAGE + '.util.DailyBackupJobService'): 'android.permission.BIND_JOB_SERVICE',
    ('receiver', 'androidx.profileinstaller.ProfileInstallReceiver'): 'android.permission.DUMP',
}


def full_name(name):
    if name.startswith('.'):
        return PACKAGE + name
    return name if '.' in name else PACKAGE + '.' + name


def manifest_errors(xml):
    root = ET.fromstring(xml)
    errors = []
    def require(condition, message):
        if not condition:
            errors.append(message)
    require(root.tag == 'manifest' and root.get('package') == PACKAGE, 'Unexpected application ID')
    sdk = root.find('uses-sdk')
    require(sdk is not None and sdk.get(A+'minSdkVersion') == '29' and sdk.get(A+'targetSdkVersion') == '36',
            'Unexpected minSdk/targetSdk')
    require(root.get(A+'sharedUserId') is None, 'Unexpected shared user ID')
    requested = set()
    declared = []
    for node in root:
        if node.tag.startswith('uses-permission'):
            name = node.get(A+'name')
            requested.add(name)
            if name in FORBIDDEN_PERMISSIONS:
                require(False, 'Forbidden local Release permission: '+str(name))
            else:
                require(name in ALLOWED_PERMISSIONS, 'Unreviewed local Release permission: '+str(name))
        elif node.tag == 'permission':
            declared.append(node)
            require(node.get(A+'name') == DYNAMIC_RECEIVER_PERMISSION
                    and node.get(A+'protectionLevel') in ('signature', '0x00000002', '0x2', '2'),
                    'Unexpected or weak declared permission: '+str(node.get(A+'name')))
    require('android.permission.RECEIVE_BOOT_COMPLETED' in requested, 'Missing boot permission')
    if DYNAMIC_RECEIVER_PERMISSION in requested or declared:
        require(len(declared) == 1 and DYNAMIC_RECEIVER_PERMISSION in requested,
                'Incomplete AndroidX receiver permission declaration')
    require(root.find('instrumentation') is None, 'Instrumentation in Release APK')
    app = root.find('application')
    if app is None:
        return errors + ['Missing application']
    require(full_name(app.get(A+'name', '')) == PACKAGE+'.AlTamamApp', 'Unexpected application class')
    require(app.get(A+'enabled', 'true') == 'true', 'Application disabled')
    for attr in ('allowBackup', 'usesCleartextTraffic'):
        require(app.get(A+attr) == 'false', 'Application must explicitly disable '+attr)
    for attr in ('debuggable', 'testOnly'):
        require(app.get(A+attr, 'false') == 'false', 'Release must not enable '+attr)
    require(app.get(A+'permission') is None, 'Unexpected application-wide permission')
    seen = set()
    for node in app:
        if node.tag not in ('activity', 'activity-alias', 'service', 'receiver', 'provider'):
            continue
        name = full_name(node.get(A+'name', ''))
        key = (node.tag, name)
        require(key not in seen, 'Duplicate component: '+name)
        seen.add(key)
        exported = node.get(A+'exported')
        require(exported in ('true', 'false'), 'Component lacks explicit exported flag: '+name)
        if exported == 'true':
            require(key in EXPORTED, 'Unexpected exported component: '+name)
            if key in EXPORTED:
                require(node.get(A+'permission') == EXPORTED[key], 'Unexpected component permission: '+name)
        if key in EXPORTED and name != 'androidx.profileinstaller.ProfileInstallReceiver':
            require(exported == 'true', 'Required component not exported: '+name)
        if name == 'androidx.core.content.FileProvider':
            require(exported == 'false' and node.get(A+'grantUriPermissions') == 'true'
                    and node.get(A+'authorities') == PACKAGE+'.attendance.camera', 'Unsafe camera FileProvider')
    required = {('activity', PACKAGE+'.ui.'+name) for name in REQUIRED_ACTIVITIES} | {
        ('service', PACKAGE+'.util.DailyBackupJobService'),
        ('receiver', PACKAGE+'.util.MidnightRolloverReceiver'),
        ('provider', 'androidx.core.content.FileProvider'),
    }
    for key in sorted(required):
        require(key in seen, 'Missing required component: '+key[1])
    for node in app:
        key = (node.tag, full_name(node.get(A+'name', '')))
        if key in required:
            require(node.get(A+'enabled', 'true') == 'true', 'Required component disabled: '+key[1])
    return errors


def check(apk, analyzer):
    with zipfile.ZipFile(apk) as archive:
        names = archive.namelist()
        if len(names) != len(set(names)):
            raise ValueError('Duplicate APK entries')
        for name in ('AndroidManifest.xml', 'classes.dex', 'resources.arsc'):
            if name not in names or archive.getinfo(name).file_size == 0:
                raise ValueError('Missing or empty APK entry: '+name)
        if archive.testzip() is not None:
            raise ValueError('APK CRC integrity failure')
    result = subprocess.run([analyzer, 'manifest', 'print', str(apk.resolve())],
                            capture_output=True, text=True, timeout=120, check=True)
    errors = manifest_errors(result.stdout)
    if errors:
        raise ValueError('; '.join(errors))
    digest = hashlib.sha256()
    with apk.open('rb') as stream:
        for block in iter(lambda: stream.read(1024 * 1024), b''):
            digest.update(block)
    return digest.hexdigest()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('apk', type=Path)
    parser.add_argument('--apkanalyzer', default=shutil.which('apkanalyzer'))
    args = parser.parse_args()
    if not args.apkanalyzer:
        print('BLOCKED: apkanalyzer not found; no APK acceptance granted.', file=sys.stderr)
        return 2
    try:
        digest = check(args.apk, args.apkanalyzer)
    except (OSError, ValueError, RuntimeError, ET.ParseError, zipfile.BadZipFile, subprocess.SubprocessError) as exc:
        # Never echo subprocess output or environment information.
        print('FAIL: '+(str(exc) if isinstance(exc, ValueError) else type(exc).__name__), file=sys.stderr)
        return 1
    print('PASS: Release APK archive and manifest policy; SHA-256='+digest)
    print('Signing, R8/JNI runtime and device acceptance remain separate.')
    return 0


if __name__ == '__main__':
    sys.exit(main())
