"""Additional regressions for device preparation; real device gates remain mandatory."""
import os
from pathlib import Path
import subprocess
import tempfile
import unittest

ROOT=Path(__file__).resolve().parents[1]
SOURCE=(ROOT/"tests/run_android_ci.sh").read_text()

class DevicePreparation(unittest.TestCase):
    def test_parallel_pair_verification_and_cleanup(self):
        self.assertLess(SOURCE.index('time python3 tests/ci_parallel_evidence.py verify-pair'),
                        SOURCE.index('time bash tests/prepare_android_sdk.sh'))
        self.assertLess(SOURCE.index('wait "$pair_pid"'),SOURCE.index('app="$CI_PREBUILT_DIR/app.apk"'))
        self.assertIn('trap cleanup_pair EXIT',SOURCE)
        self.assertIn('cleanup_emulator() {\n    cleanup_pair',SOURCE)
        self.assertIn('kill "$pair_pid"',SOURCE)
        self.assertLess(SOURCE.index('wait "$pair_pid"'),SOURCE.index('adb install "$app"'))

    def test_readiness_still_requires_actual_boot(self):
        self.assertIn("timeout 180 adb wait-for-device",SOURCE)
        self.assertIn("seq 1 90",SOURCE)
        self.assertIn("timeout 10 adb shell getprop sys.boot_completed",SOURCE)
        self.assertIn("timeout 1 adb shell getprop sys.boot_completed",SOURCE)
        self.assertIn("next_poll=$((SECONDS + 5))",SOURCE)
        self.assertIn('[[ "$booted" == true ]]',SOURCE)
        self.assertLess(SOURCE.index('wait "$boot_pid"'),SOURCE.index('adb install "$app"'))
        self.assertIn("-no-snapshot",SOURCE)

    def test_install_failures_never_reach_instrumentation(self):
        block=SOURCE.split("adb shell input keyevent 82\n",1)[1].split('log="$RUNNER_TEMP/altamam-instrumentation.log"',1)[0]
        with tempfile.TemporaryDirectory() as tmp:
            calls=Path(tmp)/"calls"
            for app_status,test_status in (("ok","ok"),("bad-exit","ok"),("bad-output","ok"),
                                           ("ok","bad-exit"),("ok","bad-output")):
                with self.subTest(app=app_status,test=test_status):
                    calls.unlink(missing_ok=True)
                    fixture=r'''
set -euo pipefail
app=app.apk
test=test.apk
adb() {
    printf '%s\n' "$2" >> "$CALLS"
    local status="$APP_STATUS"
    if [[ "$2" == test.apk ]]; then status="$TEST_STATUS"; fi
    case "$status" in
        ok) printf 'Performing Streamed Install\nSuccess\r\n' ;;
        bad-exit) echo Success; return 7 ;;
        bad-output) echo 'Failure [INSTALL_FAILED]' ;;
    esac
}
'''
                    result=subprocess.run(["bash","-c",fixture+block+"\necho INSTRUMENTATION_REACHED\n"],
                                          env=dict(os.environ,CALLS=str(calls),APP_STATUS=app_status,
                                                   TEST_STATUS=test_status),capture_output=True,text=True,timeout=10)
                    ok=app_status==test_status=="ok"
                    self.assertEqual(result.returncode==0,ok,result.stderr)
                    self.assertEqual("INSTRUMENTATION_REACHED" in result.stdout,ok)
                    self.assertEqual(calls.read_text().splitlines(),["app.apk","test.apk"] if app_status=="ok" else ["app.apk"])

    def test_preserve_hash_and_acceptance_order(self):
        for first,second in (('wait "$pair_pid"','apk-identity-signature'),
                             ('apk-identity-signature','adb install "$app"'),
                             ('adb install "$app"','adb install "$test"'),
                             ('adb install "$test"','ci_device_date_guard.py wait'),
                             ('ci_device_date_guard.py check','ci_parallel_evidence.py record'),
                             ('python3 tests/verify_device_completion.py','cp "$app" "$out/')):
            self.assertLess(SOURCE.index(first),SOURCE.index(second))
        self.assertIn('== "$app_digest"',SOURCE)
