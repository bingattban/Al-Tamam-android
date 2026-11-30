#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
D=app/src/main/java/com/altamam/app
KOTLIN_BIN=$(readlink -f "$(command -v kotlinc)")
COROUTINES_JAR="${COROUTINES_JAR:-$(dirname "$KOTLIN_BIN")/../lib/kotlinx-coroutines-core-jvm.jar}"
TMP=$(mktemp -d)
trap 'rm -rf "$TMP"' EXIT
kotlinc -classpath "$COROUTINES_JAR" "$D"/model/*.kt "$D/data/AlTamamRepositoryContract.kt" "$D/util/DateUtils.kt" "$D/util/AppDiagnostics.kt" "$D/ui/state/LoginCoordinator.kt" tests/verify_login_coordinator.kt -include-runtime -d "$TMP/login.jar"
java -cp "$TMP/login.jar:$COROUTINES_JAR" Verify_login_coordinatorKt
