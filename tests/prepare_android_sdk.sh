#!/usr/bin/env bash
# CI SDK preparation only. Reuse validated installed packages, never a saved AVD.
set -euo pipefail
: "${ANDROID_HOME:?Android SDK required}"
[[ "${CI:-}" == true && "${GITHUB_ACTIONS:-}" == true ]] || { echo 'CI only'; exit 2; }
export PATH="$ANDROID_HOME/platform-tools:$ANDROID_HOME/emulator:$ANDROID_HOME/cmdline-tools/latest/bin:$PATH"
packages=('platforms;android-36' 'build-tools;36.0.0' 'platform-tools' 'emulator' 'system-images;android-35;google_apis;x86_64')
revision_dirs=(platforms/android-36 build-tools/36.0.0 platform-tools emulator system-images/android-35/google_apis/x86_64)
case "${1:-full}" in
    full) ;;
    --build-only) packages=("${packages[@]:0:3}"); revision_dirs=("${revision_dirs[@]:0:3}") ;;
    *) exit 2 ;;
esac
(( $# <= 1 )) || exit 2
property() {
    [[ -s "$1/source.properties" ]] && grep -Fxq -- "$2" "$1/source.properties"
}
has_revision() {
    [[ -s "$1/source.properties" ]] && grep -Eq '^Pkg\.Revision=[0-9]+(\.[0-9]+)*([[:space:]].*)?$' "$1/source.properties"
}
package_ready() {
    local p
    case "$1" in
        'platforms;android-36')
            p="$ANDROID_HOME/platforms/android-36"
            property "$p" 'AndroidVersion.ApiLevel=36' && [[ -s "$p/android.jar" ]] ;;
        'build-tools;36.0.0')
            p="$ANDROID_HOME/build-tools/36.0.0"
            property "$p" 'Pkg.Revision=36.0.0' &&
                [[ -x "$p/aapt" && -x "$p/aapt2" && -x "$p/apksigner" && -x "$p/zipalign" && -x "$p/d8" ]] ;;
        'platform-tools')
            p="$ANDROID_HOME/platform-tools"
            has_revision "$p" && [[ -x "$p/adb" ]] ;;
        'emulator')
            p="$ANDROID_HOME/emulator"
            has_revision "$p" && [[ -x "$p/emulator" && -x "$p/qemu/linux-x86_64/qemu-system-x86_64" ]] ;;
        'system-images;android-35;google_apis;x86_64')
            p="$ANDROID_HOME/system-images/android-35/google_apis/x86_64"
            property "$p" 'AndroidVersion.ApiLevel=35' &&
                property "$p" 'SystemImage.Abi=x86_64' &&
                property "$p" 'SystemImage.TagId=google_apis' &&
                [[ -s "$p/system.img" && -s "$p/vendor.img" && -s "$p/ramdisk.img" && -s "$p/kernel-ranchu" ]] ;;
        *) return 1 ;;
    esac
}
missing=()
for package in "${packages[@]}"; do
    if [[ "${CI_REFRESH_ANDROID_SDK:-false}" == true ]] || ! package_ready "$package"; then
        missing+=("$package")
    else
        printf 'CI_SDK_REUSE: %s\n' "$package"
    fi
done
if (( ${#missing[@]} > 0 )); then
    printf 'CI_SDK_INSTALL: %s\n' "${missing[@]}"
    (set +o pipefail; yes | sdkmanager --licenses >/dev/null)
    sdkmanager --install "${missing[@]}"
fi
# Fail closed after installation too; never start the build with missing inputs.
for package in "${packages[@]}"; do
    package_ready "$package" || { printf 'FAIL: incomplete SDK package %s\n' "$package" >&2; exit 1; }
done
# Record installed revisions, not device data or credentials.
for p in "${revision_dirs[@]}"; do
    printf 'CI_SDK_VERSION %s ' "$p"
    grep -m1 '^Pkg.Revision=' "$ANDROID_HOME/$p/source.properties" || printf 'revision not reported\n'
done
