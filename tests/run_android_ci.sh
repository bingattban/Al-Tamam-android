#!/usr/bin/env bash
# CI only: disposable Android emulator and isolated debug application.
set -euo pipefail
cd "$(dirname "$0")/.."
: "${ANDROID_HOME:?Android SDK required}"
: "${RUNNER_TEMP:?Use an isolated CI runner}"
[[ "${CI:-}" == true && "${GITHUB_ACTIONS:-}" == true ]] || { echo 'CI only'; exit 2; }
[[ ! -e release.properties && ! -L release.properties ]] || { echo 'Release signing configuration forbidden'; exit 2; }
export PATH="$ANDROID_HOME/platform-tools:$ANDROID_HOME/emulator:$ANDROID_HOME/cmdline-tools/latest/bin:$PATH"
partition_name="${CI_DEVICE_PARTITION:-full}"
case "$partition_name" in full|attendance|repository|foundation) ;; *) exit 2 ;; esac
[[ "$partition_name" == full || -n "${CI_PREBUILT_DIR:-}" ]] || exit 2
# The downloaded pair belongs to this attempt. Hash validation does not need
# the Android SDK; overlap it with SDK preparation, without accepting it early.
pair_pid=''
cleanup_pair() {
    if [[ -n "$pair_pid" ]]; then
        kill "$pair_pid" 2>/dev/null || true
        wait "$pair_pid" 2>/dev/null || true
    fi
}
trap cleanup_pair EXIT
if [[ -n "${CI_PREBUILT_DIR:-}" ]]; then
    (
        TIMEFORMAT='CI_TIMING apk-pair-verify %3R seconds'
        time python3 tests/ci_parallel_evidence.py verify-pair "$CI_PREBUILT_DIR"
    ) &
    pair_pid=$!
fi
# Check installed SDK packages before contacting the package repository.
# A fresh disposable AVD is still created on every run.
TIMEFORMAT='CI_TIMING android-sdk-install %3R seconds'
time bash tests/prepare_android_sdk.sh
[[ -e /dev/kvm ]] || { echo 'KVM unavailable; device acceptance not run'; exit 2; }
sudo chmod 666 /dev/kvm
# CI-09: boot the same fresh emulator while Gradle performs build checks.
export ANDROID_AVD_HOME="$RUNNER_TEMP/altamam-avd"
mkdir -p "$ANDROID_AVD_HOME"
printf 'no\n' | avdmanager create avd -n altamam-ci -k 'system-images;android-35;google_apis;x86_64' --force
emulator -avd altamam-ci -no-window -no-audio -no-snapshot -no-boot-anim -gpu swiftshader_indirect -accel on -port 5554 > "$RUNNER_TEMP/altamam-emulator.log" 2>&1 &
emulator_pid=$!
export ANDROID_SERIAL=emulator-5554
boot_pid=''
cleanup_emulator() {
    cleanup_pair
    if [[ -n "$boot_pid" ]]; then kill "$boot_pid" 2>/dev/null || true; fi
    timeout 15 adb emu kill >/dev/null 2>&1 || true
    kill "$emulator_pid" 2>/dev/null || true
    if [[ -n "$boot_pid" ]]; then wait "$boot_pid" 2>/dev/null || true; fi
}
trap cleanup_emulator EXIT
(
    TIMEFORMAT='CI_TIMING emulator-boot %3R seconds'
    time (
timeout 180 adb wait-for-device
booted=false
for _ in $(seq 1 90); do
    if [[ "$(timeout 10 adb shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" == 1 ]]; then booted=true; break; fi
    kill -0 "$emulator_pid" || exit 1
    # Keep all 90 original full probes and their 10s ADB timeout.
    # During the original five-second pause, check responsive ADB once per
    # second so a completed boot need not wait for the next full probe.
    next_poll=$((SECONDS + 5))
    while (( SECONDS < next_poll )); do
        sleep 1
        if (( SECONDS >= next_poll )); then break; fi
        if [[ "$(timeout 1 adb shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" == 1 ]]; then
            booted=true
            break 2
        fi
        kill -0 "$emulator_pid" || exit 1
    done
done
[[ "$booted" == true ]]
    )
) &
boot_pid=$!
# First compile, lint and assemble the disposable test pair. No artifact published yet.
if [[ -n "${CI_PREBUILT_DIR:-}" ]]; then
    # The asynchronous digest check must finish successfully before use.
    wait "$pair_pid"
    pair_pid=''
    app="$CI_PREBUILT_DIR/app.apk"
    test="$CI_PREBUILT_DIR/test.apk"
    # Shared compile/lint timings belong to the one build job, not this device.
    cat "$CI_PREBUILT_DIR/build-timing.log"
else
TIMEFORMAT='CI_TIMING android-build %3R seconds'
time bash tests/run_android_build_checks.sh debug
app=app/build/outputs/apk/debug/app-debug.apk
test=app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
fi
[[ -s "$app" && -s "$test" ]]
: "${GITHUB_SHA:?Commit identity required}"
[[ "$GITHUB_SHA" =~ ^[0-9a-f]{40}$ ]]
[[ "$(git rev-parse HEAD)" == "$GITHUB_SHA" ]]
app_digest=$(sha256sum "$app" | cut -d " " -f1)
TIMEFORMAT='CI_TIMING apk-identity-signature %3R seconds'
time (
"$ANDROID_HOME/build-tools/36.0.0/apksigner" verify "$app"
"$ANDROID_HOME/build-tools/36.0.0/apksigner" verify "$test"
"$ANDROID_HOME/build-tools/36.0.0/aapt" dump badging "$app" | grep -F "package: name='com.altamam.app.acceptance'" >/dev/null
"$ANDROID_HOME/build-tools/36.0.0/aapt" dump badging "$test" | grep -F "package: name='com.altamam.app.acceptance.test'" >/dev/null
)
# Require both merged manifests to preserve acceptance network isolation.
"$ANDROID_HOME/build-tools/36.0.0/aapt" dump permissions "$app" > "$RUNNER_TEMP/altamam-apk-permissions.txt"
python3 tests/check_build_integrity.py local-apk "$RUNNER_TEMP/altamam-apk-permissions.txt"
"$ANDROID_HOME/build-tools/36.0.0/aapt" dump permissions "$test" > "$RUNNER_TEMP/altamam-test-apk-permissions.txt"
python3 tests/check_build_integrity.py local-test-apk "$RUNNER_TEMP/altamam-test-apk-permissions.txt"
# The isolated APK must be built and verified AND the emulator ready.
wait "$boot_pid"
boot_pid=''
adb shell input keyevent 82
# The verified APKs are installed exactly once, in the original order.
# An explicit ADB success line is required as well as a successful exit.
TIMEFORMAT='CI_TIMING apk-install-app %3R seconds'
time install_output=$(adb install "$app")
printf '%s\n' "$install_output"
grep -Fxq 'Success' <<< "$(printf '%s' "$install_output" | tr -d '\r')"
TIMEFORMAT='CI_TIMING apk-install-test %3R seconds'
time install_output=$(adb install "$test")
printf '%s\n' "$install_output"
grep -Fxq 'Success' <<< "$(printf '%s' "$install_output" | tr -d '\r')"
log="$RUNNER_TEMP/altamam-instrumentation.log"
TIMEFORMAT='CI_TIMING instrumentation %3R seconds'
instrumentation_args=()
if [[ "$partition_name" != full ]]; then instrumentation_args=(-e ci_partition "$partition_name"); fi
# Date-relative fixtures must not cross official Yemen midnight during this bounded run.
# No clock mutation, retry, skipped check or change to the production login policy.
TIMEFORMAT='CI_TIMING official-date-guard %3R seconds'
time device_day=$(python3 tests/ci_device_date_guard.py wait)
printf 'CI_DATE_GUARD: official date=%s\n' "$device_day"
TIMEFORMAT='CI_TIMING instrumentation %3R seconds'
time timeout 600 adb shell am instrument -w -r "${instrumentation_args[@]}" com.altamam.app.acceptance.test/com.altamam.app.FoundationInstrumentation | tee "$log"
python3 tests/ci_device_date_guard.py check "$device_day"
# The separate process-restart gate runs only after the original foundation
# instrumentation. Failure prevents recording or publishing device evidence.
if [[ "$partition_name" == foundation || "$partition_name" == full ]]; then
    restart_log="$RUNNER_TEMP/altamam-restart-probe.log"
    bash tests/run_android_restart_probe.sh | tee "$restart_log"
    [[ $(grep -Fxc 'PASS_RESTART_PROBE: approval and encrypted baseline survived distinct Android processes' "$restart_log") == 1 ]]
    printf '%s\n' 'PASS_RESTART_PROBE: approval and encrypted baseline survived distinct Android processes' >> "$log"
fi
if [[ "$partition_name" != full ]]; then
    python3 tests/ci_parallel_evidence.py record "$CI_PREBUILT_DIR" "$partition_name" "$log" "$RUNNER_TEMP/altamam-shard-evidence"
    exit 0
fi
# am instrument may return 0 even if assertions fail: require explicit success.
[[ $(grep -Fc 'PASS: fresh V8, corruption preservation' "$log" || true) == 1 ]]
[[ $(grep -Ec '^INSTRUMENTATION_CODE: -1[[:space:]]*$' "$log" || true) == 1 ]]
if grep -Eq 'FAIL:|INSTRUMENTATION_FAILED|INSTRUMENTATION_ABORTED' "$log"; then exit 1; fi
# Require evidence of every named check, once and in the registered order.
python3 tests/check_instrumentation_result.py "$log"
python3 tests/verify_device_completion.py "$log"
# Validate candidate shard coverage against the same complete device run.
python3 tests/ci_device_partitions.py "$log"
# Only expose a signed, isolated APK after real device checks passed.
out="$RUNNER_TEMP/altamam-test-artifact"
[[ ! -e "$out" && ! -L "$out" ]] || { echo 'Stale artifact directory forbidden'; exit 2; }
mkdir "$out"
cp "$app" "$out/Al-Tamam-V8-acceptance-debug.apk"
[[ "$(sha256sum "$out/Al-Tamam-V8-acceptance-debug.apk" | cut -d " " -f1)" == "$app_digest" ]]
printf "%s\n" "$GITHUB_SHA" > "$out/SOURCE_COMMIT.txt"
(cd "$out" && sha256sum Al-Tamam-V8-acceptance-debug.apk > SHA256SUMS.txt)
echo 'PASS: isolated Android acceptance and APK signature'
