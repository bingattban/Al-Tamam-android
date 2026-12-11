#!/usr/bin/env bash
# Local ZIP workflow: fresh disposable emulator only. No Git or upload.
set -euo pipefail
cd "$(dirname "$0")/.."
if [[ $# -lt 1 || $# -gt 2 || ! "$1" =~ ^emulator-[0-9]+$ ]]; then
    echo 'Usage: bash tests/run_local_android_acceptance.sh emulator-5554 [--offline]' >&2; exit 2
fi
serial=$1
build_args=()
if [[ $# == 2 ]]; then [[ "$2" == --offline ]] || exit 2; build_args+=(--offline); fi
sdk=${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}
[[ -n "$sdk" ]] || { echo 'BLOCKED: configure Android SDK' >&2; exit 2; }
adb="$sdk/platform-tools/adb"
aapt="$sdk/build-tools/36.0.0/aapt"
signer="$sdk/build-tools/36.0.0/apksigner"
for bin in "$adb" "$aapt" "$signer"; do [[ -x "$bin" ]] || { echo 'BLOCKED: Android SDK tools missing' >&2; exit 2; }; done
command -v timeout >/dev/null || { echo 'BLOCKED: timeout missing' >&2; exit 2; }
[[ ! -e release.properties && ! -L release.properties ]] || { echo 'Release signing configuration forbidden' >&2; exit 2; }
check_device() {
    [[ "$("$adb" -s "$serial" get-state)" == device ]] || return 1
    [[ "$("$adb" -s "$serial" shell getprop ro.kernel.qemu | tr -d '\r')" == 1 ]] || return 1
    [[ "$("$adb" -s "$serial" shell getprop sys.boot_completed | tr -d '\r')" == 1 ]] || return 1
    local packages
    packages=$("$adb" -s "$serial" shell pm list packages | tr -d '\r') || return 1
    if grep -Eq '^package:com\.altamam\.app(\.acceptance(\.test)?)?$' <<< "$packages"; then
        echo 'BLOCKED: use a fresh emulator without Al-Tamam or acceptance packages' >&2; return 1
    fi
}
umask 077
out=$(mktemp -d "${TMPDIR:-/tmp}/altamam-local-acceptance.XXXXXXXX")
printf 'Local evidence directory: %s\n' "$out"
trap 'rc=$?; printf "%s\n" "$rc" > "$out/exit-code.txt"' EXIT
python3 tests/acceptance_source_evidence.py capture "$out/source.json"
check_device
bash tests/run_android_build_checks.sh debug "${build_args[@]}" 2>&1 | tee "$out/build.log"
app=app/build/outputs/apk/debug/app-debug.apk
test=app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
[[ -s "$app" && -s "$test" ]]
python3 - "$sdk" <<'PYAPK'
import sys
from pathlib import Path
sys.path.insert(0, 'tests')
from review_local_acceptance_evidence import check_apk_tools
try:
    check_apk_tools(Path.cwd(), sys.argv[1])
except (OSError, ValueError):
    sys.exit('FAIL: APK certificate, signature or permission verification')
PYAPK
"$aapt" dump badging "$app" | grep -F "package: name='com.altamam.app.acceptance'" >/dev/null
"$aapt" dump badging "$test" | grep -F "package: name='com.altamam.app.acceptance.test'" >/dev/null
"$aapt" dump permissions "$app" > "$out/permissions.txt"
python3 tests/check_build_integrity.py local-apk "$out/permissions.txt"
"$aapt" dump permissions "$test" > "$out/test-permissions.txt"
python3 tests/check_build_integrity.py local-test-apk "$out/test-permissions.txt"
sha256sum "$app" "$test" > "$out/SHA256SUMS.txt"
python3 tests/acceptance_source_evidence.py verify "$out/source.json"
check_device
sha256sum -c "$out/SHA256SUMS.txt"
"$adb" -s "$serial" install "$app"
"$adb" -s "$serial" install "$test"
timeout 600 "$adb" -s "$serial" shell am instrument -w -r com.altamam.app.acceptance.test/com.altamam.app.FoundationInstrumentation | tee "$out/instrumentation.log"
python3 tests/check_instrumentation_result.py "$out/instrumentation.log"
# Use the same restart probe as CI, with the exact SDK and explicit emulator.
PATH="$sdk/platform-tools:$PATH" bash tests/run_android_restart_probe.sh "$serial" "$out"
sha256sum -c "$out/SHA256SUMS.txt"
python3 tests/acceptance_source_evidence.py verify "$out/source.json"
printf '%s\n' 'PASS: isolated local Android instrumentation and exact APK checksums (not phase closure)'
# No uninstall or reset; use a new disposable emulator for another run.
