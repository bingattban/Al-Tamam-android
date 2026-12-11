#!/usr/bin/env bash
# CI only, on the previously installed and verified disposable APK pair.
set -euo pipefail
[[ "${CI:-}" == true && "${GITHUB_ACTIONS:-}" == true ]] || exit 2
: "${RUNNER_TEMP:?Isolated CI runner required}"
[[ "${ANDROID_SERIAL:-}" == emulator-5554 ]] || exit 2
[[ "$(adb shell getprop ro.kernel.qemu | tr -d '\r')" == 1 ]] || exit 2
[[ "$(adb shell getprop sys.boot_completed | tr -d '\r')" == 1 ]] || exit 2
run_id=$(python3 -c 'import uuid; print(uuid.uuid4())')
out=$(mktemp -d "$RUNNER_TEMP/altamam-restart.XXXXXXXX")
run_phase() {
    local phase=$1 log="$out/$1.log"
    timeout 120 adb shell am instrument -w -r -e restart_phase "$phase" -e restart_run "$run_id" com.altamam.app.acceptance.test/com.altamam.app.FoundationInstrumentation | tee "$log"
    [[ $(grep -Ec "^PASS_RESTART: $phase[[:space:]]*$" "$log" || true) == 1 ]]
    [[ $(grep -Ec '^INSTRUMENTATION_CODE: -1[[:space:]]*$' "$log" || true) == 1 ]]
    if grep -Eq 'FAIL:|INSTRUMENTATION_FAILED|INSTRUMENTATION_ABORTED' "$log"; then return 1; fi
}
run_phase prepare
# Explicitly stop only the isolated test target; never clear data or uninstall.
timeout 20 adb shell am force-stop com.altamam.app.acceptance
run_phase verify
echo 'PASS: migration approval and encrypted baseline survived independent Android processes'
