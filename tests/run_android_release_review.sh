#!/usr/bin/env bash
# Build and inspect the unsigned local Release, without publishing or installing it.
set -euo pipefail
cd "$(dirname "$0")/.."
: "${ANDROID_HOME:?Android SDK required}"
release_dir=app/build/outputs/apk/release
apk="$release_dir/app-release-unsigned.apk"
# Reject stale outputs rather than deleting user files or accepting an old APK.
[[ ! -e "$release_dir" && ! -L "$release_dir" ]] || { echo 'BLOCKED: pre-existing Release output; use a fresh workspace' >&2; exit 2; }
analyzer="$ANDROID_HOME/cmdline-tools/latest/bin/apkanalyzer"
[[ -x "$analyzer" ]] || { echo 'BLOCKED: apkanalyzer unavailable' >&2; exit 2; }
bash tests/run_android_build_checks.sh release
[[ -d "$release_dir" && ! -L "$release_dir" && -s "$apk" && ! -L "$apk" && -f "$apk" ]] || { echo 'FAIL: missing fresh unsigned Release APK' >&2; exit 1; }
python3 tests/check_release_apk.py "$apk" --apkanalyzer "$analyzer"
echo 'PASS: unsigned local Release review (not installed or published)'
