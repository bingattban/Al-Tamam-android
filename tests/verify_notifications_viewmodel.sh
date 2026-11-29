#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
D=app/src/main/java/com/altamam/app
KOTLIN_BIN=$(readlink -f "$(command -v kotlinc)")
COROUTINES_JAR="${COROUTINES_JAR:-$(dirname "$KOTLIN_BIN")/../lib/kotlinx-coroutines-core-jvm.jar}"
if [[ ! -f "$COROUTINES_JAR" ]]; then
    echo 'Set COROUTINES_JAR to a real kotlinx-coroutines-core-jvm jar' >&2
    exit 1
fi
TMP=$(mktemp -d)
trap 'rm -rf "$TMP"' EXIT
kotlinc -classpath "$COROUTINES_JAR" tests/home_vm_stubs/ViewModel.kt "$D"/model/*.kt "$D/ui/state/NotificationsViewModel.kt" "$D/util/DateUtils.kt" "$D/util/AlertPresentationPolicy.kt" tests/verify_notifications_viewmodel.kt -include-runtime -d "$TMP/notifications.jar"
java -cp "$TMP/notifications.jar:$COROUTINES_JAR" Verify_notifications_viewmodelKt
