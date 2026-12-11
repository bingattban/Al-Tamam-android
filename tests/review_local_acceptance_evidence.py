#!/usr/bin/env python3
"""Read-only review of unsigned evidence for an exact extracted source version.
Never closes a phase, authenticates a host, or authorizes deployment.
"""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import stat
import subprocess
import sys

from acceptance_source_evidence import source_inventory
from check_build_integrity import local_apk_permissions
from check_instrumentation_result import accepted

DB_MARKERS = (
    'PASS: 11 schema files and 11 SQL fixture suites',
    'PASS: pilot role direct login and privilege screening',
    'PASS: transaction-local durability and timeout policy',
    'PASS: signed JWT gateway and live role/session denial',
    'PASS: real gateway normal/override, commit failure, rollback, contention and replay',
)
BUILD_MARKERS = tuple('PASS: ' + name for name in (
    'toolchain', 'compile-dependencies', 'runtime-dependencies',
    'test-compile-dependencies', 'test-dependencies', 'kotlin-compile', 'lint', 'assemble',
))
APK_PATHS = ('app/build/outputs/apk/debug/app-debug.apk',
             'app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk')
LIMIT = 16 * 1024 * 1024


def read_file(directory, name):
    # Only fixed filenames; never traverse paths found inside evidence.
    path = directory / name
    with os.fdopen(os.open(path, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK), 'rb') as f:
        before = os.fstat(f.fileno())
        if not stat.S_ISREG(before.st_mode) or before.st_size > LIMIT:
            raise ValueError('unsafe evidence file')
        data = f.read(LIMIT + 1)
        after = os.fstat(f.fileno())
        if len(data) != before.st_size or len(data) > LIMIT or (before.st_size, before.st_mtime_ns, before.st_ctime_ns) != (after.st_size, after.st_mtime_ns, after.st_ctime_ns):
            raise ValueError('evidence changed while reading')
    return data


def markers_present(text, markers):
    lines = text.splitlines()
    return all(lines.count(marker) == 1 for marker in markers) and not any(line.lstrip().startswith(('FAIL:', 'BLOCKED:', 'ERROR:', 'Traceback (')) for line in lines)


def restart_logs_pass(prepare, verify):
    """Consistency only; neither unsigned log proves a trusted device."""
    for phase, text in (('prepare', prepare), ('verify', verify)):
        lines = text.splitlines()
        if not markers_present(text, ('PASS_RESTART: ' + phase,)):
            return False
        if [line.strip() for line in lines if line.lstrip().startswith('PASS_RESTART:')] != ['PASS_RESTART: ' + phase]:
            return False
        if [line.strip() for line in lines if line.lstrip().startswith('INSTRUMENTATION_CODE:')] != ['INSTRUMENTATION_CODE: -1']:
            return False
        if any('INSTRUMENTATION_FAILED' in line or 'INSTRUMENTATION_ABORTED' in line for line in lines):
            return False
    return True


def unittest_pass(text):
    lines = [line.strip() for line in text.splitlines() if line.strip()]
    summaries = [i for i, line in enumerate(lines)
                 if re.fullmatch(r'Ran [1-9][0-9]* tests? in [0-9.]+s', line)]
    # Buffered stdout diagnostics can follow unittest's stderr summary.
    return (len(summaries) == 1 and lines.count('OK') == 1
            and summaries[0] + 1 < len(lines) and lines[summaries[0] + 1] == 'OK'
            and not any(line.startswith(('FAILED (', 'FAIL:', 'BLOCKED:', 'ERROR:', 'Traceback (')) for line in lines))


def cloud_logs_pass(host, jwt, database):
    return unittest_pass(host) and unittest_pass(jwt) and markers_present(database, DB_MARKERS)


MIGRATION_MARKERS = (
    'Prerequisites available; no rehearsal executed.',
    'PASS: synthetic JVM export matches typed 30-table PostgreSQL rehearsal contract',
    'PASS: actual JVM rebuild, Python signer, RSA verification, malformed and altered document rejection',
)
MIGRATION_TRUE = ('constraint_failure_rolled_back', 'active_target_rejected',
                  'full_row_baseline_unchanged', 'catalog_baseline_unchanged',
                  'nonempty_target_rejected', 'operational_history_rejected', 'other_organization_seeded',
                  'lock_timeout_rejected', 'contention_retry_verified', 'contention_baseline_unchanged',
                  'late_readback_mismatch_rejected', 'late_failure_no_retry', 'late_failure_baseline_unchanged', 'retry_budget_exhausted')
MIGRATION_FALSE = ('write_authorized', 'deployment_authorized', 'phase_closed')


def migration_logs_pass(text, source):
    """Validate the exact current bridge suite and final unsigned rehearsal report."""
    if not markers_present(text, MIGRATION_MARKERS):
        return False
    lines = [line.strip() for line in text.splitlines() if line.strip()]
    if any(line.startswith(('Exception in thread', 'FAILED', 'error:')) for line in lines):
        return False
    expected = {p.stem for p in (source / 'tests').glob('verify_migration_*.kt')}
    expected.add('verify_cloud_migration_preflight')
    runs = [line[4:] for line in lines if line.startswith('RUN ')]
    if len(expected) < 2 or len(runs) != len(expected) or set(runs) != expected:
        return False
    # Reject duplicate JSON keys and multiple report candidates.
    def pairs(items):
        obj = {}
        for key, value in items:
            if key in obj:
                raise ValueError('duplicate report key')
            obj[key] = value
        return obj
    candidates = [line for line in lines if line.startswith('{')]
    if len(candidates) != 1 or candidates[0] != lines[-1]:
        return False
    try:
        report = json.loads(candidates[0], object_pairs_hook=pairs)
    except ValueError:
        return False
    if type(report) is not dict or set(report) != {'mode', 'plan_sha256', 'runs', 'table_count', *MIGRATION_TRUE, *MIGRATION_FALSE}:
        return False
    return (report['mode'] == 'isolated-postgres-rehearsal'
            and type(report['plan_sha256']) is str and bool(re.fullmatch(r'[0-9a-f]{64}', report['plan_sha256']))
            and type(report['runs']) is int and report['runs'] == 2
            and type(report['table_count']) is int and report['table_count'] == 30
            and all(report[k] is True for k in MIGRATION_TRUE)
            and all(report[k] is False for k in MIGRATION_FALSE))


def apk_digest(root, relative):
    """Read only the fixed build output, never a path from an evidence log."""
    path = root / relative
    for parent in (path, *path.parents):
        if parent.is_symlink():
            raise ValueError('symbolic link in APK path')
        if parent == root:
            break
    with os.fdopen(os.open(path, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK), 'rb') as f:
        before = os.fstat(f.fileno())
        if not stat.S_ISREG(before.st_mode) or not 0 < before.st_size <= 512 * 1024 * 1024:
            raise ValueError('invalid APK output')
        digest = hashlib.sha256()
        remaining = before.st_size
        while remaining:
            block = f.read(min(remaining, 1024 * 1024))
            if not block:
                raise ValueError('APK truncated')
            digest.update(block)
            remaining -= len(block)
        after = os.fstat(f.fileno())
        identity = lambda st: (st.st_dev, st.st_ino, st.st_size, st.st_mtime_ns, st.st_ctime_ns)
        if f.read(1) or identity(before) != identity(after):
            raise ValueError('APK changed while hashing')
        if identity(path.stat(follow_symlinks=False)) != identity(after):
            raise ValueError('APK replaced while hashing')
    return digest.hexdigest()


def check_apk_tools(source, sdk):
    """Recheck actual APKs using a caller-selected trusted Android SDK."""
    tools = Path(sdk) / 'build-tools' / '36.0.0'
    for tool in ('apksigner', 'aapt'):
        if not (tools / tool).is_file() or not os.access(tools / tool, os.X_OK):
            raise ValueError('Android SDK build-tools 36.0.0 required')
    fingerprints = []
    for i, path in enumerate(APK_PATHS):
        apk = str((source / path).absolute())
        try:
            signature = subprocess.run([str((tools / 'apksigner').absolute()), 'verify', '--print-certs', apk],
                                       check=True, capture_output=True, text=True, timeout=120)
            result = subprocess.run([str((tools / 'aapt').absolute()), 'dump', 'permissions', apk],
                                    check=True, capture_output=True, text=True, timeout=120)
        except (subprocess.SubprocessError, OSError) as exc:
            raise ValueError('APK verification failed') from exc
        # Debug acceptance APKs must use one identical signing certificate.
        certs = re.findall(r'^Signer #([1-9][0-9]*) certificate SHA-256 digest: ([0-9a-fA-F]{64})$',
                           signature.stdout, re.MULTILINE)
        if len(certs) != 1 or certs[0][0] != '1':
            raise ValueError('expected exactly one APK signer certificate')
        fingerprints.append(certs[0][1].lower())
        if not local_apk_permissions(result.stdout, test_apk=bool(i)):
            raise ValueError('actual APK permission or package mismatch')
    if fingerprints[0] != fingerprints[1]:
        raise ValueError('acceptance APK signer mismatch')


def review(source, evidence, mode, *, verify_apks=False, android_sdk=None):
    source, evidence = Path(source), Path(evidence)
    if mode not in ('android', 'postgresql', 'migration') or evidence.is_symlink() or not evidence.is_dir():
        raise ValueError('invalid review input')
    if mode != 'android' and (verify_apks or android_sdk is not None):
        raise ValueError('APK options apply only to Android')
    verify_apks = verify_apks or android_sdk is not None
    manifest = source_inventory(source)
    names = ['source.json', 'exit-code.txt']
    names += (['build.log', 'permissions.txt', 'test-permissions.txt', 'SHA256SUMS.txt', 'instrumentation.log', 'restart-prepare.log', 'restart-verify.log'] if mode == 'android'
              else ['host.log', 'jwt.log', 'postgresql.log'] if mode == 'postgresql' else ['migration.log'])
    files = {name: read_file(evidence, name) for name in names}
    if files['source.json'] != manifest or files['exit-code.txt'] != b'0\n':
        raise ValueError('source mismatch or nonzero exit')
    texts = {name: files[name].decode('utf-8') for name in names if name != 'source.json'}
    if mode == 'android':
        checksums = texts['SHA256SUMS.txt'].splitlines()
        checksums_valid = len(checksums) == 2 and all(re.fullmatch(r'[0-9a-f]{64}  ' + re.escape(path), row) for path, row in zip(APK_PATHS, checksums))
        ok = (markers_present(texts['build.log'], BUILD_MARKERS)
              and local_apk_permissions(texts['permissions.txt'])
              and local_apk_permissions(texts['test-permissions.txt'], test_apk=True)
              and checksums_valid and accepted(texts['instrumentation.log'])
              and restart_logs_pass(texts['restart-prepare.log'], texts['restart-verify.log']))
    elif mode == 'postgresql':
        ok = cloud_logs_pass(texts['host.log'], texts['jwt.log'], texts['postgresql.log'])
    else:
        ok = migration_logs_pass(texts['migration.log'], source)
    if ok and verify_apks:
        expected = [row.split('  ', 1)[0] for row in checksums]
        if [apk_digest(source, path) for path in APK_PATHS] != expected:
            raise ValueError('APK checksum mismatch')
        if android_sdk is not None:
            check_apk_tools(source, android_sdk)
        if [apk_digest(source, path) for path in APK_PATHS] != expected:
            raise ValueError('APK changed during review')
    if not ok or source_inventory(source) != manifest or any(read_file(evidence, name) != data for name, data in files.items()):
        raise ValueError('incomplete, failed or changed evidence')
    return {'mode': mode, 'source_sha256': hashlib.sha256(manifest).hexdigest(),
            'evidence_sha256': {name: hashlib.sha256(data).hexdigest() for name, data in files.items()},
            'unsigned_evidence_consistent': True, 'independently_verified': False,
            'apk_bytes_matched': verify_apks, 'apk_signatures_and_permissions_checked': android_sdk is not None,
            'phase_closed': False, 'phase_129_allowed': False, 'write_authorized': False,
            'deployment_authorized': False}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('mode', choices=('android', 'postgresql', 'migration'))
    parser.add_argument('source', help='exact original extracted version used for the tests')
    parser.add_argument('evidence', help='local evidence directory from that run')
    parser.add_argument('--verify-apks', action='store_true', help='compare actual fixed APK outputs to recorded checksums')
    parser.add_argument('--android-sdk', help='also recheck APK signatures and merged permissions with trusted SDK build-tools 36.0.0')
    args = parser.parse_args()
    try:
        result = review(args.source, args.evidence, args.mode, verify_apks=args.verify_apks, android_sdk=args.android_sdk)
    except (OSError, ValueError):
        print('REJECT: missing, unsafe, failed or mismatched evidence', file=sys.stderr)
        return 1
    print(json.dumps(result, indent=2, sort_keys=True))
    return 0


if __name__ == '__main__':
    sys.exit(main())
