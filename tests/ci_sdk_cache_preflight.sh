#!/usr/bin/env bash
# Read-only probe for exact, previously tested emulator packages on the known runner image.
# It never installs anything or changes the final SDK validation.
set -euo pipefail
: "${ANDROID_HOME:?Android SDK required}"
[[ "${CI:-}" == true && "${GITHUB_ACTIONS:-}" == true ]] || exit 2
emulator="$ANDROID_HOME/emulator"
image="$ANDROID_HOME/system-images/android-35/google_apis/x86_64"
property() { [[ -s "$1/source.properties" ]] && grep -Fxq -- "$2" "$1/source.properties"; }
if [[ "${ImageVersion:-unknown}" == 20261122.23.1 ]] &&
    property "$emulator" 'Pkg.Revision=37.3.10' &&
    [[ -x "$emulator/emulator" && -x "$emulator/qemu/linux-x86_64/qemu-system-x86_64" ]] &&
    property "$image" 'Pkg.Revision=9' &&
    property "$image" 'AndroidVersion.ApiLevel=35' &&
    property "$image" 'SystemImage.Abi=x86_64' &&
    property "$image" 'SystemImage.TagId=google_apis' &&
    [[ -s "$image/system.img" && -s "$image/vendor.img" && -s "$image/ramdisk.img" && -s "$image/kernel-ranchu" ]]; then
    printf 'preinstalled=true\n'
else
    printf 'preinstalled=false\n'
fi
