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
kotlinc -classpath "$COROUTINES_JAR" tests/home_vm_stubs/ViewModel.kt "$D"/model/*.kt "$D/ui/state/AuditLogViewModel.kt" "$D/util/DateUtils.kt" tests/verify_audit_viewmodel.kt -include-runtime -d "$TMP/audit.jar"
java -cp "$TMP/audit.jar:$COROUTINES_JAR" Verify_audit_viewmodelKt
