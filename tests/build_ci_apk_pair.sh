#!/usr/bin/env bash
# Build a single disposable APK pair for every device in this run.
set -euo pipefail
cd "$(dirname "$0")/.."
[[ "${CI:-}" == true && "${GITHUB_ACTIONS:-}" == true ]] || exit 2
: "${RUNNER_TEMP:?}" "${ANDROID_HOME:?}" "${GITHUB_SHA:?}"
[[ "$(git rev-parse HEAD)" == "$GITHUB_SHA" ]]
[[ ! -e release.properties && ! -L release.properties ]]
bash tests/prepare_android_sdk.sh --build-only
out="$RUNNER_TEMP/altamam-build-input"
mkdir "$out"
TIMEFORMAT='CI_TIMING android-build %3R seconds'
{ time bash tests/run_android_build_checks.sh debug; } 2>&1 | tee "$out/build-timing.log"
app=app/build/outputs/apk/debug/app-debug.apk
test=app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
[[ -s "$app" && -s "$test" ]]
"$ANDROID_HOME/build-tools/36.0.0/apksigner" verify "$app"
"$ANDROID_HOME/build-tools/36.0.0/apksigner" verify "$test"
"$ANDROID_HOME/build-tools/36.0.0/aapt" dump badging "$app" | grep -F "package: name='com.altamam.app.acceptance'" >/dev/null
"$ANDROID_HOME/build-tools/36.0.0/aapt" dump badging "$test" | grep -F "package: name='com.altamam.app.acceptance.test'" >/dev/null
"$ANDROID_HOME/build-tools/36.0.0/aapt" dump permissions "$app" > "$RUNNER_TEMP/altamam-apk-permissions.txt"
python3 tests/check_build_integrity.py local-apk "$RUNNER_TEMP/altamam-apk-permissions.txt"
"$ANDROID_HOME/build-tools/36.0.0/aapt" dump permissions "$test" > "$RUNNER_TEMP/altamam-test-apk-permissions.txt"
python3 tests/check_build_integrity.py local-test-apk "$RUNNER_TEMP/altamam-test-apk-permissions.txt"
if [[ -n "${CI_FIELD_VERSION:-}" ]]; then
    "$ANDROID_HOME/build-tools/36.0.0/aapt" dump badging "$app" > "$RUNNER_TEMP/altamam-field-badging.txt"
    python3 tests/check_field_apk_version.py "$RUNNER_TEMP/altamam-field-badging.txt" "$CI_FIELD_VERSION"
fi
cp "$app" "$out/app.apk"
cp "$test" "$out/test.apk"
python3 tests/ci_parallel_evidence.py create-pair "$out"
python3 tests/ci_parallel_evidence.py verify-pair "$out"
