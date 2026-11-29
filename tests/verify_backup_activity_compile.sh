#!/usr/bin/env bash
# Compile the actual backup UI against typed Android test doubles. Not an APK or UI runtime test.
set -euo pipefail
cd "$(dirname "$0")/.."
S=tests/kotlin_stubs
D=app/src/main/java/com/altamam/app
KOTLIN_BIN=$(readlink -f "$(command -v kotlinc)")
COROUTINES_JAR="${COROUTINES_JAR:-$(dirname "$KOTLIN_BIN")/../lib/kotlinx-coroutines-core-jvm.jar}"
[[ -f "$COROUTINES_JAR" ]] || { echo 'Set COROUTINES_JAR to a real kotlinx-coroutines-core-jvm jar' >&2; exit 1; }
kotlinc -classpath "$1:$COROUTINES_JAR" "$S"/{AndroidAppcompatUi,android_content_4,android_os_1,AndroidR,android_text_3,AndroidGraphics,android_view_0,android_widget_2,MaterialButtons,MaterialToolbar,MaterialUi,UiFake,BackupActivityResults,AndroidUri,BackupActivityBaseFake}.kt \
    tests/compose_stubs/*.kt "$D/ui/compose/TamamDesignTokens.kt" tests/home_vm_stubs/ViewModel.kt "$D/util/LifecycleTaskQueue.kt" "$D/util/GuardedFileTransfer.kt" "$D/ui/state/AuditLogViewModel.kt" "$D/ui/state/BackupViewModel.kt" "$D/ui/BackupActivity.kt" "$D/ui/AuditLogActivity.kt" -d "$2"
