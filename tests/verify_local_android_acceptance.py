"""Orchestration tests only; simulated executables never constitute device acceptance."""
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest
from check_instrumentation_result import STAGES
from acceptance_source_evidence import FILES, DIRECTORIES

ROOT = Path(__file__).resolve().parents[1]


class LocalAndroidAcceptanceTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.root = Path(self.tmp.name)
        self.tests = self.root / 'tests'
        self.tests.mkdir()
        for name in DIRECTORIES:
            (self.root / name).mkdir(parents=True, exist_ok=True)
        for name in FILES:
            shutil.copyfile(ROOT / name, self.root / name)
        for name in ('run_local_android_acceptance.sh', 'run_android_restart_probe.sh', 'check_instrumentation_result.py', 'check_build_integrity.py', 'acceptance_source_evidence.py', 'review_local_acceptance_evidence.py'):
            shutil.copyfile(ROOT / 'tests' / name, self.tests / name)
        self.sdk = self.root / 'sdk'
        self.env = dict(os.environ, ANDROID_HOME=str(self.sdk), ANDROID_SDK_ROOT=str(self.sdk),
                        TMPDIR=str(self.root), CALLS=str(self.root/'calls'))
        self.env['MOCK_STAGES'] = '\n'.join(
            ['INSTRUMENTATION_STATUS: altamam_stage='+s for s in STAGES]
            + ['PASS_STAGE: '+s for s in STAGES]
            + ['PASS: fresh V8, corruption preservation', 'INSTRUMENTATION_CODE: -1'])
        self.executable(self.sdk/'platform-tools/adb', '''#!/bin/bash
set -eu
printf '%s\n' "$*" >> "$CALLS"
[[ "$1" == -s && "$2" == emulator-5554 ]] || exit 9
shift 2
case "$*" in
  get-state) echo device;;
  'shell getprop ro.kernel.qemu') echo "${MOCK_QEMU:-1}";;
  'shell getprop sys.boot_completed') echo 1;;
  'shell pm list packages') printf 'package:android\n%s\n' "${MOCK_EXISTING:-}";;
  'install '*) [[ "${MOCK_INSTALL:-0}" == 0 ]];;
  'shell am instrument '*'-e acceptance_restart_phase '*)
    phase=$8
    if [[ "$phase" == verify && "${MOCK_RESTART:-ok}" == missing ]]; then exit 0; fi
    echo "PASS_RESTART: $phase"
    if [[ "$phase" == verify && "${MOCK_RESTART:-ok}" == duplicate ]]; then echo "PASS_RESTART: $phase"; fi
    if [[ "$phase" == verify && "${MOCK_RESTART:-ok}" == failure ]]; then echo 'FAIL: synthetic'; fi
    echo 'INSTRUMENTATION_CODE: -1';;
  'shell am force-stop com.altamam.app.acceptance') [[ "${MOCK_RESTART:-ok}" != stop ]];;
  'shell pidof com.altamam.app.acceptance || true') if [[ "${MOCK_RESTART:-ok}" == pid ]]; then echo 123; fi;;
  'shell am instrument '*) printf '%s\n' "$MOCK_STAGES";;
  *) exit 9;;
esac
''')
        self.executable(self.sdk/'build-tools/36.0.0/apksigner', '''#!/bin/bash
[[ ${MOCK_SIGNER:-0} == 0 ]] || exit 1
cert=$(printf '%064d' 1)
if [[ "$3" == *androidTest* && ${MOCK_CERT_MISMATCH:-0} == 1 ]]; then cert=$(printf '%064d' 2); fi
printf 'Signer #1 certificate SHA-256 digest: %s\n' "$cert"
''')
        self.executable(self.sdk/'build-tools/36.0.0/aapt', '''#!/bin/bash
if [[ $2 == permissions ]]; then
    if [[ "$3" == *androidTest* ]]; then
        echo "package: com.altamam.app.acceptance.test"
        if [[ "${MOCK_TEST_INTERNET:-0}" == 1 ]]; then echo "uses-permission: name='android.permission.INTERNET'"; fi
    else
        echo "package: com.altamam.app.acceptance"
        echo "uses-permission: name='android.permission.RECEIVE_BOOT_COMPLETED'"
    fi
    exit 0
fi
[[ $2 == badging ]] || exit 9
if [[ "$3" == *androidTest* ]]; then echo "package: name='com.altamam.app.acceptance.test'"; else echo "package: name='${MOCK_PACKAGE:-com.altamam.app.acceptance}'"; fi
''')
        self.executable(self.tests/'run_android_build_checks.sh', '''#!/bin/bash
set -eu
[[ $1 == debug ]] || exit 9
printf '%s\n' "BUILD $*" >> "$CALLS"
mkdir -p app/build/outputs/apk/{debug,androidTest/debug}
printf 'app' > app/build/outputs/apk/debug/app-debug.apk
printf 'test' > app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
if [[ ${MOCK_DRIFT:-0} == 1 ]]; then echo changed >> README.md; fi
''')

    def executable(self, path, content):
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(content)
        path.chmod(0o700)

    def run_gate(self, serial='emulator-5554', **env):
        return subprocess.run(['bash', str(self.tests/'run_local_android_acceptance.sh'), serial, '--offline'],
                              capture_output=True, text=True, env=dict(self.env, **env), timeout=20)

    def calls(self):
        path = self.root/'calls'
        return path.read_text() if path.exists() else ''

    def test_reject_physical_device_and_non_emulator(self):
        self.assertNotEqual(self.run_gate('physical-serial').returncode, 0)
        self.assertEqual(self.calls(), '')
        self.assertNotEqual(self.run_gate(MOCK_QEMU='0').returncode, 0)
        self.assertNotIn('BUILD', self.calls())

    def test_reject_existing_app_before_build(self):
        for package in ('com.altamam.app', 'com.altamam.app.acceptance', 'com.altamam.app.acceptance.test'):
            self.assertNotEqual(self.run_gate(MOCK_EXISTING='package:'+package).returncode, 0)
        self.assertNotIn('BUILD', self.calls())

    def test_reject_wrong_apk_or_failed_signature_before_install(self):
        self.assertNotEqual(self.run_gate(MOCK_PACKAGE='com.altamam.app').returncode, 0)
        self.assertNotEqual(self.run_gate(MOCK_SIGNER='1').returncode, 0)
        self.assertNotIn(' install ', self.calls())

    def test_reject_network_permission_in_test_apk_before_install(self):
        result = self.run_gate(MOCK_TEST_INTERNET='1')
        self.assertNotEqual(result.returncode, 0)
        self.assertNotIn(' install ', self.calls())
        self.assertIn('FAIL: APK certificate, signature or permission verification', result.stderr)

    def test_reject_distinct_apk_signers_before_install(self):
        result = self.run_gate(MOCK_CERT_MISMATCH='1')
        self.assertNotEqual(result.returncode, 0)
        self.assertNotIn(' install ', self.calls())

    def test_require_complete_instrumentation_and_install_success(self):
        for env in ({'MOCK_STAGES': 'INSTRUMENTATION_CODE: -1'}, {'MOCK_INSTALL': '1'}):
            result = self.run_gate(**env)
            self.assertNotEqual(result.returncode, 0)
            self.assertNotIn('PASS: isolated local Android', result.stdout)

    def test_restart_failure_blocks_local_acceptance(self):
        for mode in ('missing', 'duplicate', 'failure', 'stop', 'pid'):
            with self.subTest(mode=mode):
                result = self.run_gate(MOCK_RESTART=mode)
                self.assertNotEqual(result.returncode, 0, result.stdout + result.stderr)
                self.assertNotIn('PASS: isolated local Android instrumentation', result.stdout)

    def test_source_change_during_build_blocks_install(self):
        result = self.run_gate(MOCK_DRIFT='1')
        self.assertNotEqual(result.returncode, 0)
        self.assertNotIn('install app/', self.calls())
        evidence = next(self.root.glob('altamam-local-acceptance.*'))
        self.assertNotEqual((evidence/'exit-code.txt').read_text().strip(), '0')
        self.assertTrue((evidence/'source.json').is_file())
        self.assertTrue((evidence/'build.log').is_file())

    def test_success_requires_explicit_serial_and_both_apks(self):
        result = self.run_gate()
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn('PASS: isolated local Android', result.stdout)
        self.assertIn('BUILD debug --offline', self.calls())
        self.assertIn('install app/build/outputs/apk/debug/app-debug.apk', self.calls())
        self.assertIn('install app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk', self.calls())
        self.assertNotIn('uninstall', self.calls())
        self.assertLess(self.calls().index('acceptance_restart_phase prepare'), self.calls().index('am force-stop'))
        self.assertLess(self.calls().index('am force-stop'), self.calls().index('acceptance_restart_phase verify'))
        evidence = list(self.root.glob('altamam-local-acceptance.*'))
        self.assertEqual(len(evidence), 1)
        self.assertEqual(len((evidence[0]/'SHA256SUMS.txt').read_text().splitlines()), 2)
        self.assertEqual((evidence[0]/'exit-code.txt').read_text().strip(), '0')
        self.assertTrue((evidence[0]/'source.json').is_file())
        self.assertIn('PASS_RESTART: prepare', (evidence[0]/'restart-prepare.log').read_text())
        self.assertIn('PASS_RESTART: verify', (evidence[0]/'restart-verify.log').read_text())


if __name__ == '__main__':
    unittest.main()
