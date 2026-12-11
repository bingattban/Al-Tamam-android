#!/usr/bin/env bash
# Run only on the fresh acceptance emulator after the existing instrumentation suite.
set -euo pipefail
[[ $# == 2 && "$1" =~ ^emulator-[0-9]+$ && -d "$2" ]] || exit 2
serial=$1
out=$2
package=com.altamam.app.acceptance
runner=com.altamam.app.acceptance.test/com.altamam.app.FoundationInstrumentation
[[ "$(adb -s "$serial" get-state)" == device ]]
[[ "$(adb -s "$serial" shell getprop ro.kernel.qemu | tr -d '\r')" == 1 ]]
[[ "$(adb -s "$serial" shell getprop sys.boot_completed | tr -d '\r')" == 1 ]]
for phase in prepare verify; do
    log="$out/restart-$phase.log"
    [[ ! -e "$log" && ! -L "$log" ]]
    timeout 90 adb -s "$serial" shell am instrument -w -r \
        -e acceptance_restart_phase "$phase" "$runner" | tr -d '\r' | tee "$log"
    [[ $(grep -Fxc "PASS_RESTART: $phase" "$log" || true) == 1 ]]
    [[ $(grep -Ec '^INSTRUMENTATION_CODE: -1[[:space:]]*$' "$log" || true) == 1 ]]
    [[ $(grep -Ec '^[[:space:]]*INSTRUMENTATION_CODE:' "$log" || true) == 1 ]]
    [[ $(grep -Ec '^[[:space:]]*PASS_RESTART:' "$log" || true) == 1 ]]
    if grep -Eq 'FAIL:|INSTRUMENTATION_FAILED|INSTRUMENTATION_ABORTED' "$log"; then exit 1; fi
    if [[ "$phase" == prepare ]]; then
        timeout 15 adb -s "$serial" shell am force-stop "$package"
        # pidof exits nonzero when no process is present. Distinguish ADB failure
        # from an empty result by checking the connection again.
        pids=$(timeout 15 adb -s "$serial" shell "pidof $package || true")
        [[ -z "$(printf '%s' "$pids" | tr -d '[:space:]')" ]]
        [[ "$(adb -s "$serial" get-state)" == device ]]
    fi
done
echo 'PASS: isolated Android approval and baseline survived distinct processes'
