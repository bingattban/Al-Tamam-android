#!/usr/bin/env bash
# Disposable CI emulator only. Two independent instrumentation processes,
# no reinstall, app-data clearing, device reset or production APK.
set -euo pipefail
cd "$(dirname "$0")/.."
[[ "${CI:-}" == true && "${GITHUB_ACTIONS:-}" == true ]] || exit 2
[[ "${ANDROID_SERIAL:-}" == emulator-5554 ]] || exit 2
: "${RUNNER_TEMP:?Isolated CI runner required}"
[[ "$(adb shell getprop ro.kernel.qemu | tr -d '\r')" == 1 ]]
out=$(mktemp -d "$RUNNER_TEMP/altamam-restart.XXXXXXXX")
nonce=$(python3 -c 'import uuid; print(uuid.uuid4())')
component=com.altamam.app.acceptance.test/com.altamam.app.FoundationInstrumentation
probe() {
    local mode=$1
    timeout 120 adb shell am instrument -w -r -e restart_probe "$mode" -e restart_nonce "$nonce" "$component" |
        tee "$out/$mode.log"
}
probe prepare
adb shell am force-stop com.altamam.app.acceptance
adb shell am force-stop com.altamam.app.acceptance.test
for package in com.altamam.app.acceptance com.altamam.app.acceptance.test; do
    # pidof exits 1 when no matching process exists; other errors fail closed.
    rc=0
    pid=$(adb shell pidof "$package") || rc=$?
    [[ "$rc" == 1 && -z "$pid" ]]
done
probe verify
python3 - "$nonce" "$out/prepare.log" "$out/verify.log" <<'PY'
import pathlib
import re
import sys

nonce, *paths = sys.argv[1:]
pids = []
for mode, path in zip(("prepare", "verify"), paths):
    data = pathlib.Path(path).read_text(encoding="utf-8")
    if re.search(r'FAIL:|INSTRUMENTATION_FAILED|INSTRUMENTATION_ABORTED', data):
        sys.exit("FAIL: restart probe rejected")
    if re.findall(r'^INSTRUMENTATION_CODE: (-?\d+)\s*$', data, re.M) != ["-1"]:
        sys.exit("FAIL: restart probe incomplete")
    markers = re.findall(r'^RESTART_PROBE_PASS: (\w+) ([0-9a-f-]+) pid=([1-9][0-9]*)\s*$', data, re.M)
    if len(markers) != 1 or markers[0][:2] != (mode, nonce):
        sys.exit("FAIL: restart probe identity mismatch")
    pids.append(markers[0][2])
if pids[0] == pids[1]:
    sys.exit("FAIL: restart probe did not change process")
print("PASS_RESTART_PROBE: approval and encrypted baseline survived distinct Android processes")
PY
