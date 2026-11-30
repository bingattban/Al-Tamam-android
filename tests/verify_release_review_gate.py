"""Run the Release review orchestrator with isolated synthetic build and analyzer."""
from pathlib import Path
import os
import shutil
import subprocess
import sys
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[1]


class ReleaseReviewGate(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        tests = self.root / 'tests'
        tests.mkdir()
        shutil.copyfile(ROOT / 'tests/run_android_release_review.sh', tests / 'run_android_release_review.sh')
        (tests / 'run_android_build_checks.sh').write_text('''#!/usr/bin/env bash
set -euo pipefail
[[ "$1" == release ]]
echo build >> trace
[[ "${FAIL_BUILD:-0}" == 0 ]]
mkdir -p app/build/outputs/apk/release
if [[ "${MISSING_APK:-0}" == 0 ]]; then printf fixture > app/build/outputs/apk/release/app-release-unsigned.apk; fi
''')
        (tests / 'check_release_apk.py').write_text('''import os, sys
from pathlib import Path
assert sys.argv[1] == 'app/build/outputs/apk/release/app-release-unsigned.apk'
assert sys.argv[2] == '--apkanalyzer'
assert Path(sys.argv[3]).is_file()
assert Path(sys.argv[1]).read_bytes() == b'fixture'
with open('trace', 'a') as f: f.write('manifest\\n')
sys.exit(int(os.environ.get('FAIL_MANIFEST', '0')))
''')
        self.sdk = self.root / 'sdk'
        self.analyzer = self.sdk / 'cmdline-tools/latest/bin/apkanalyzer'
        self.analyzer.parent.mkdir(parents=True)
        self.analyzer.write_text('#!/bin/sh\nexit 0\n')
        self.analyzer.chmod(0o700)
        self.env = {**os.environ, 'ANDROID_HOME': str(self.sdk), 'FAIL_BUILD': '0',
                    'MISSING_APK': '0', 'FAIL_MANIFEST': '0'}

    def run_gate(self):
        proc = subprocess.run(['bash', str(self.root / 'tests/run_android_release_review.sh')],
                              env=self.env, capture_output=True, text=True, timeout=10)
        trace = self.root / 'trace'
        return proc, trace.read_text().splitlines() if trace.exists() else []

    def test_success_requires_build_then_manifest(self):
        proc, trace = self.run_gate()
        self.assertEqual(proc.returncode, 0, proc.stderr)
        self.assertEqual(trace, ['build', 'manifest'])
        self.assertIn('PASS: unsigned local Release review', proc.stdout)

    def test_build_failure_blocks_manifest(self):
        self.env['FAIL_BUILD'] = '1'
        proc, trace = self.run_gate()
        self.assertNotEqual(proc.returncode, 0)
        self.assertEqual(trace, ['build'])
        self.assertNotIn('PASS:', proc.stdout)

    def test_missing_artifact_blocks_manifest(self):
        self.env['MISSING_APK'] = '1'
        proc, trace = self.run_gate()
        self.assertNotEqual(proc.returncode, 0)
        self.assertEqual(trace, ['build'])

    def test_manifest_rejection_blocks_success(self):
        self.env['FAIL_MANIFEST'] = '1'
        proc, trace = self.run_gate()
        self.assertNotEqual(proc.returncode, 0)
        self.assertEqual(trace, ['build', 'manifest'])
        self.assertNotIn('PASS:', proc.stdout)

    def test_stale_directory_preserved(self):
        stale = self.root / 'app/build/outputs/apk/release'
        stale.mkdir(parents=True)
        sentinel = stale / 'app-release-unsigned.apk'
        sentinel.write_bytes(b'old')
        proc, trace = self.run_gate()
        self.assertNotEqual(proc.returncode, 0)
        self.assertEqual(trace, [])
        self.assertEqual(sentinel.read_bytes(), b'old')

    def test_missing_analyzer_blocks_build(self):
        self.analyzer.unlink()
        proc, trace = self.run_gate()
        self.assertNotEqual(proc.returncode, 0)
        self.assertEqual(trace, [])
