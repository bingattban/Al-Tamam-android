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
kotlinc -classpath "$COROUTINES_JAR" tests/home_vm_stubs/ViewModel.kt "$D"/model/*.kt "$D/ui/state/ReportsViewModel.kt" "$D/ui/state/CalendarAnalyticsViewModel.kt" "$D/util/DateUtils.kt" "$D/util/QuickAttendanceParser.kt" tests/verify_reporting_viewmodels.kt -include-runtime -d "$TMP/reporting.jar"
java -cp "$TMP/reporting.jar:$COROUTINES_JAR" Verify_reporting_viewmodelsKt
