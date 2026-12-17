#!/usr/bin/env bash
# Build only: no test accounts, hosted calls, release credentials or installation.
set -euo pipefail
cd "$(dirname "$0")/.."
[[ ! -e release.properties && ! -L release.properties && "${ALTAMAM_SIGNED_RELEASE:-}" != true ]]
# Never echo configuration values. Empty pair retains manual pilot only when allowed.
if [[ "${ALTAMAM_PILOT_REQUIRE_CONFIG:-false}" == true &&
      ( -z "${ALTAMAM_PILOT_URL:-}" || -z "${ALTAMAM_PILOT_PUBLISHABLE_KEY:-}" ) ]]; then
    echo 'Required Cloud Pilot public configuration is missing; check repository Variables' >&2
    exit 1
fi
if [[ -n "${ALTAMAM_PILOT_URL:-}" || -n "${ALTAMAM_PILOT_PUBLISHABLE_KEY:-}" ]]; then
    if [[ "${ALTAMAM_PILOT_URL:-}" != "https://mdsgceocupnlqawyfael.supabase.co" ||
          ! "${ALTAMAM_PILOT_PUBLISHABLE_KEY:-}" =~ ^sb_publishable_[A-Za-z0-9_-]{16,256}$ ]]; then
        echo 'Invalid Cloud Pilot public configuration' >&2
        exit 1
    fi
fi
# CI uses the workflow's increasing run number; reruns keep the same version.
# A local build is version 1 unless the operator explicitly selects a preview number.
pilot_version="${ALTAMAM_PILOT_PREVIEW_VERSION:-}"
if [[ "${GITHUB_ACTIONS:-}" == true ]]; then
    [[ -z "$pilot_version" && "${GITHUB_RUN_NUMBER:-}" =~ ^[1-9][0-9]{0,9}$ ]]
    [[ "$GITHUB_RUN_NUMBER" -lt 2100000000 ]]
    pilot_version=$((GITHUB_RUN_NUMBER + 1))
fi
if [[ -n "$pilot_version" ]]; then
    [[ "$pilot_version" =~ ^[1-9][0-9]{0,9}$ && "$pilot_version" -ge 2 && "$pilot_version" -le 2100000000 ]]
fi
python3 tests/check_build_integrity.py wrapper
# Record the actual checkout, not the PR head metadata (CI may build a merge ref).
source_commit=$(git rev-parse --verify HEAD)
[[ "$source_commit" =~ ^[0-9a-f]{40}$ ]]
if [[ -n "${GITHUB_SHA:-}" && "$source_commit" != "$GITHUB_SHA" ]]; then
    echo 'Cloud Pilot checkout does not match CI source SHA' >&2
    exit 1
fi
sdk="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
[[ -n "$sdk" ]]
aapt="$sdk/build-tools/36.0.0/aapt2"
[[ -x "$aapt" ]]
out=$(mktemp -d "${TMPDIR:-/tmp}/altamam-cloud-pilot.XXXXXXXX")
args=(--console=plain --no-build-cache --no-configuration-cache)
bash gradlew "${args[@]}" -PacceptanceSandbox=true :app:assembleDebug
normal=app/build/outputs/apk/debug/app-debug.apk
[[ -f "$normal" ]]
"$aapt" dump badging "$normal" > "$out/normal.txt"
grep -F "package: name='com.altamam.app.acceptance'" "$out/normal.txt" | grep -F "versionCode='1'"
if grep -Fq 'android.permission.INTERNET' "$out/normal.txt" ||
   grep -Fq 'android.permission.ACCESS_NETWORK_STATE' "$out/normal.txt" ||
   grep -Fq 'CloudPilotActivity' "$out/normal.txt"; then
    echo 'Normal acceptance APK includes pilot network surface' >&2
    exit 1
fi
"$aapt" dump resources "$normal" > "$out/normal-resources.txt"
if grep -Fq 'pilot_embedded_publishable_key' "$out/normal-resources.txt"; then
    echo 'Normal acceptance APK includes pilot configuration' >&2
    exit 1
fi
if [[ -n "$pilot_version" ]]; then
    args+=("-PcloudPilotVersion=$pilot_version")
fi
bash gradlew "${args[@]}" -PacceptanceSandbox=true -PcloudPilot=true :app:lintDebug :app:assembleDebug
[[ -f "$normal" ]]
"$aapt" dump badging "$normal" > "$out/pilot.txt"
grep -F "package: name='com.altamam.app.cloudpilot'" "$out/pilot.txt" | grep -F "versionCode='${pilot_version:-1}'"
if [[ -n "$pilot_version" ]]; then
    grep -F "package: name='com.altamam.app.cloudpilot'" "$out/pilot.txt" | grep -F "versionName='1.0-pilot.$pilot_version'"
fi
printf 'CLOUD_PILOT_VERSION_CODE=%s\n' "${pilot_version:-1}"
grep -F "uses-permission: name='android.permission.INTERNET'" "$out/pilot.txt"
grep -F "uses-permission: name='android.permission.ACCESS_NETWORK_STATE'" "$out/pilot.txt"
grep -F "launchable-activity: name='com.altamam.app.pilot.CloudPilotActivity'" "$out/pilot.txt"
if grep -Fq "launchable-activity: name='com.altamam.app.ui.LoginActivity'" "$out/pilot.txt"; then
    echo 'Pilot unexpectedly exposes local sign-in' >&2
    exit 1
fi
"$aapt" dump resources "$normal" > "$out/pilot-resources.txt"
grep -Fq 'pilot_embedded_publishable_key' "$out/pilot-resources.txt"
if [[ -n "${ALTAMAM_PILOT_PUBLISHABLE_KEY:-}" ]]; then
    grep -Fq -- "$ALTAMAM_PILOT_PUBLISHABLE_KEY" "$out/pilot-resources.txt"
    echo 'CLOUD_PILOT_EMBEDDED_PUBLIC_CONFIG_MATCH'
else
    echo 'CLOUD_PILOT_MANUAL_CONFIG'
fi
# Output deliberately separate from normal signed/test APK publication.
mkdir -p "$out/delivery"
cp "$normal" "$out/delivery/Al-Tamam-Cloud-Pilot-debug.apk"
# Verify the exact delivered APK; certificate fingerprint is public evidence,
# not a permanent field-signing approval. Do not print raw certificate output.
apksigner="$sdk/build-tools/36.0.0/apksigner"
[[ -x "$apksigner" ]]
"$apksigner" verify --print-certs "$out/delivery/Al-Tamam-Cloud-Pilot-debug.apk" > "$out/pilot-signature.txt"
python3 server/cloud_pilot_signer_fingerprint.py "$out/pilot-signature.txt"
rm -- "$out/pilot-signature.txt"
[[ "$(git rev-parse --verify HEAD)" == "$source_commit" ]]
printf '%s\n' "$source_commit" > "$out/delivery/SOURCE_COMMIT.txt"
(cd "$out/delivery" &&
    sha256sum Al-Tamam-Cloud-Pilot-debug.apk SOURCE_COMMIT.txt > SHA256SUMS &&
    sha256sum -c SHA256SUMS)
# Exercise the independent verifier on the real delivery bytes before exposing
# the upload directory. The rehearsal ZIP is outside that directory.
(cd "$out/delivery" &&
    python3 -m zipfile -c "$out/pilot-review.zip" Al-Tamam-Cloud-Pilot-debug.apk SOURCE_COMMIT.txt SHA256SUMS)
python3 server/cloud_pilot_verify_artifact.py "$out/pilot-review.zip" --expected-source "$source_commit"
rm -- "$out/pilot-review.zip"
printf 'CLOUD_PILOT_SOURCE_COMMIT=%s\n' "$source_commit"
if [[ -n "${GITHUB_OUTPUT:-}" ]]; then
    printf 'directory=%s\n' "$out/delivery" >> "$GITHUB_OUTPUT"
fi
printf 'CLOUD_PILOT_BUILD_MATCH (not live acceptance): %s\n' "$out/delivery"
