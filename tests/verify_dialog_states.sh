#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
D=app/src/main/java/com/altamam/app
KOTLIN_BIN=$(readlink -f "$(command -v kotlinc)")
COROUTINES_JAR="${COROUTINES_JAR:-$(dirname "$KOTLIN_BIN")/../lib/kotlinx-coroutines-core-jvm.jar}"
TMP=$(mktemp -d)
trap 'rm -rf "$TMP"' EXIT
kotlinc -classpath "$COROUTINES_JAR" "$D"/model/*.kt "$D/ui/state/EmployeeProfileState.kt" "$D/ui/state/QuickAttendanceState.kt" tests/verify_dialog_states.kt -include-runtime -d "$TMP/dialogs.jar"
java -cp "$TMP/dialogs.jar:$COROUTINES_JAR" Verify_dialog_statesKt
