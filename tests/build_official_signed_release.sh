#!/usr/bin/env bash
# Only trusted main after successful acceptance. No private files in source or artifacts.
set -euo pipefail
set +x
umask 077
cd "$(dirname "$0")/.."
[[ "${CI:-}" == true && "${GITHUB_ACTIONS:-}" == true &&
   "${GITHUB_EVENT_NAME:-}" == workflow_run && "${GITHUB_REF:-}" == refs/heads/main ]] ||
    { echo 'BLOCKED: official signing requires trusted main CI' >&2; exit 2; }
: "${RUNNER_TEMP:?}" "${ANDROID_HOME:?}" "${ACCEPTED_SHA:?}" "${GITHUB_SHA:?}"
[[ "$(git rev-parse HEAD)" == "$ACCEPTED_SHA" && "$ACCEPTED_SHA" == "$GITHUB_SHA" ]] ||
    { echo 'BLOCKED: source is not the accepted main commit' >&2; exit 2; }
for name in KEYSTORE_BASE64 KEYSTORE_PASSWORD KEY_ALIAS KEY_PASSWORD; do
    [[ -n "${!name:-}" ]] || { echo "BLOCKED: missing signing secret $name" >&2; exit 2; }
done
[[ ! -e release.properties && ! -L release.properties && ! -e keystore.properties && ! -L keystore.properties ]] ||
    { echo 'BLOCKED: local signing properties present' >&2; exit 2; }
apk_dir=app/build/outputs/apk/release
bundle_dir=app/build/outputs/bundle/release
out="$RUNNER_TEMP/altamam-official-release"
for path in "$apk_dir" "$bundle_dir" "$out"; do
    [[ ! -e "$path" && ! -L "$path" ]] || { echo 'BLOCKED: stale Release output' >&2; exit 2; }
done
private_dir=$(mktemp -d "$RUNNER_TEMP/altamam-signing.XXXXXXXX")
trap 'rm -rf -- "$private_dir"' EXIT
trap 'exit 130' INT
trap 'exit 143' TERM
export KEYSTORE_FILE="$private_dir/bingattban.keystore"
printf '%s' "$KEYSTORE_BASE64" | base64 --decode > "$KEYSTORE_FILE"
unset KEYSTORE_BASE64
[[ -s "$KEYSTORE_FILE" ]] || { echo 'BLOCKED: empty keystore' >&2; exit 2; }
chmod 600 "$KEYSTORE_FILE"
# Export only the public certificate; password is read from the environment.
keytool -exportcert -keystore "$KEYSTORE_FILE" -storepass:env KEYSTORE_PASSWORD \
    -alias "$KEY_ALIAS" > "$private_dir/certificate.der"
[[ -s "$private_dir/certificate.der" ]]
fingerprint=$(sha256sum "$private_dir/certificate.der" | cut -d' ' -f1)
[[ "$fingerprint" =~ ^[0-9a-f]{64}$ ]]
export ALTAMAM_SIGNED_RELEASE=true
# No daemon reuse, task-output cache, configuration cache, or secret CLI arguments.
bash ./gradlew --no-daemon --no-build-cache --no-configuration-cache --console=plain \
    -PacceptanceSandbox=false -PsqlcipherProbe=false :app:assembleRelease :app:bundleRelease
unset KEYSTORE_FILE KEYSTORE_PASSWORD KEY_ALIAS KEY_PASSWORD ALTAMAM_SIGNED_RELEASE
rm -rf -- "$private_dir"
apk="$apk_dir/app-release.apk"
aab="$bundle_dir/app-release.aab"
for file in "$apk" "$aab"; do
    [[ -f "$file" && -s "$file" && ! -L "$file" ]] ||
        { echo 'FAIL: missing fresh signed Release output' >&2; exit 1; }
done
analyzer="$ANDROID_HOME/cmdline-tools/latest/bin/apkanalyzer"
signer="$ANDROID_HOME/build-tools/36.0.0/apksigner"
[[ -x "$analyzer" && -x "$signer" ]]
python3 tests/check_release_apk.py "$apk" --apkanalyzer "$analyzer"
report=$("$signer" verify --print-certs "$apk")
actual=$(printf '%s\n' "$report" | sed -n 's/^Signer #1 certificate SHA-256 digest: //p')
[[ $(printf '%s\n' "$report" | grep -Ec '^Signer #[0-9]+ certificate SHA-256 digest:') == 1 &&
   "${actual,,}" == "$fingerprint" ]] ||
    { echo 'FAIL: APK signer does not match supplied keystore' >&2; exit 1; }
# Verify every non-signature entry in the bundle and its leaf signer.
java tests/VerifySignedBundle.java "$aab" "$fingerprint"
mkdir "$out"
cp "$apk" "$out/Al-Tamam-release.apk"
cp "$aab" "$out/Al-Tamam-release.aab"
printf '%s\n' "$ACCEPTED_SHA" > "$out/SOURCE_COMMIT.txt"
printf '%s\n' "$fingerprint" > "$out/SIGNER_SHA256.txt"
(cd "$out" && sha256sum Al-Tamam-release.apk Al-Tamam-release.aab > SHA256SUMS.txt &&
    sha256sum -c SHA256SUMS.txt)
echo 'PASS: signed APK and AAB verified against the official certificate'
