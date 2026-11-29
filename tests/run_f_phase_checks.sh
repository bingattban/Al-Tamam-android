#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
# Time the existing commands without changing arguments, exit status or suite inventory.
kotlinc() {
    local output=unknown previous=''
    for arg in "$@"; do
        if [[ "$previous" == -d ]]; then output=${arg##*/}; break; fi
        previous=$arg
    done
    local TIMEFORMAT="CI_TIMING kotlinc-$output %3R seconds"
    time command kotlinc "$@"
}
java() {
    local TIMEFORMAT='CI_TIMING java-execution %3R seconds'
    local label=unknown arg
    for arg in "$@"; do
        if [[ "$arg" =~ ^[A-Za-z][A-Za-z0-9_]*Kt$ ]]; then label=$arg; break; fi
        if [[ "$arg" == *.jar && "$arg" != *:* ]]; then label=${arg##*/}; fi
    done
    if [[ "${ALTAMAM_CI_CASE_TIMING:-0}" == 1 ]]; then
        TIMEFORMAT+=
    time command java "$@"
}
bash() {
    local TIMEFORMAT="CI_TIMING ${1##*/} %3R seconds"
    time command bash "$@"
}
python3() {
    local TIMEFORMAT="CI_TIMING python-${1##*/} %3R seconds"
    time command python3 "$@"
}
if [[ "${ALTAMAM_CI_CASE_TIMING:-0}" == 1 ]]; then
    python3 -m unittest discover -s tests -p 'verify_*.py' -v --durations 0
else
    python3 -m unittest discover -s tests -p 'verify_*.py' -v
fi
D=app/src/main/java/com/altamam/app
TMP_DIR=$(mktemp -d)
trap 'rm -rf "$TMP_DIR"' EXIT
# Record only suites that actually return success.
completed="$TMP_DIR/completed.txt"
mark_suite() { printf '%s\n' "$1" >> "$completed"; }
# At most two independent workers. Wait for both even when the first fails;
# publish their coverage records only if both complete successfully.
finish_pair() {
    local left=$1 right=$2 prefix=$3 left_rc=0 right_rc=0
    wait "$left" || left_rc=$?
    wait "$right" || right_rc=$?
    cat "$TMP_DIR/$prefix-left.log" "$TMP_DIR/$prefix-right.log"
    if (( left_rc != 0 || right_rc != 0 )); then
        printf 'FAIL: parallel host group %s (left=%s right=%s)\n' "$prefix" "$left_rc" "$right_rc" >&2
        return 1
    fi
    cat "$TMP_DIR/$prefix-left.completed" "$TMP_DIR/$prefix-right.completed" >> "$completed"
}

kotlinc tests/kotlin_stubs/{AndroidContent,AndroidPackageInfo,AndroidBase64,AndroidOsClock,AndroidKeystore,AndroidDb,AndroidSqlite,AndroidValues,AndroidJson,AppFake}.kt \
  "$D"/data/AlTamamRepository*.kt "$D"/data/local/*.kt "$D"/model/*.kt "$D"/security/*.kt \
  "$D"/util/{DateUtils,MonthlyShiftPolicy,AttendanceCorrectionRules,DailyRolloverRules,AttendanceGapAnalyzer,AlertPresentationPolicy,QuickAttendanceParser,EmployeeImportPlanner,PdfStatusStyle,ReportDateRanges,PdfEmployeePagination,ExportPresentation}.kt \
  -d "$TMP_DIR/foundation.jar"
printf '%s\n' 'Kotlin compilation with test-only Android stubs passed; not an APK build.'
# CI-07: independent compilations use separate jars and coverage logs.
(
    completed="$TMP_DIR/foundation-suites-left.completed"
    : > "$completed"
kotlinc -classpath "$TMP_DIR/foundation.jar" -Xfriend-paths="$TMP_DIR/foundation.jar" tests/verify_attendance_layers.kt -include-runtime -d "$TMP_DIR/attendance-layers.jar"
java -cp "$TMP_DIR/attendance-layers.jar:$TMP_DIR/foundation.jar" Verify_attendance_layersKt
mark_suite verify_attendance_layers
kotlinc -classpath "$TMP_DIR/foundation.jar" -Xfriend-paths="$TMP_DIR/foundation.jar" tests/verify_account_reporting_layers.kt -include-runtime -d "$TMP_DIR/account-reporting.jar"
java -cp "$TMP_DIR/account-reporting.jar:$TMP_DIR/foundation.jar" Verify_account_reporting_layersKt
mark_suite verify_account_reporting_layers
kotlinc -classpath "$TMP_DIR/foundation.jar" tests/verify_rbac_repository.kt -include-runtime -d "$TMP_DIR/rbac.jar"
java -cp "$TMP_DIR/rbac.jar:$TMP_DIR/foundation.jar" Verify_rbac_repositoryKt
mark_suite verify_rbac_repository
) > "$TMP_DIR/foundation-suites-left.log" 2>&1 &
left_pid=$!
(
    completed="$TMP_DIR/foundation-suites-right.completed"
    : > "$completed"
kotlinc -classpath "$TMP_DIR/foundation.jar" -Xfriend-paths="$TMP_DIR/foundation.jar" tests/verify_employee_import_layers.kt -include-runtime -d "$TMP_DIR/employee-import.jar"
java -cp "$TMP_DIR/employee-import.jar:$TMP_DIR/foundation.jar" Verify_employee_import_layersKt
mark_suite verify_employee_import_layers
kotlinc -classpath "$TMP_DIR/foundation.jar" -Xfriend-paths="$TMP_DIR/foundation.jar" tests/verify_backup_audit_layers.kt -include-runtime -d "$TMP_DIR/backup-audit.jar"
java -cp "$TMP_DIR/backup-audit.jar:$TMP_DIR/foundation.jar" Verify_backup_audit_layersKt
mark_suite verify_backup_audit_layers
kotlinc -classpath "$TMP_DIR/foundation.jar" -Xfriend-paths="$TMP_DIR/foundation.jar" tests/verify_db_corruption_policy.kt -include-runtime -d "$TMP_DIR/db-corruption.jar"
java -cp "$TMP_DIR/db-corruption.jar:$TMP_DIR/foundation.jar" Verify_db_corruption_policyKt
mark_suite verify_db_corruption_policy
) > "$TMP_DIR/foundation-suites-right.log" 2>&1 &
right_pid=$!
finish_pair "$left_pid" "$right_pid" foundation-suites
bash tests/verify_backup_activity_compile.sh "$TMP_DIR/foundation.jar" "$TMP_DIR/backup-ui.jar"
printf '%s\n' 'Backup and audit activity compilation with typed Android test stubs passed. Compose screens require the real Gradle build.'
# Special suites have their own classpath or runner; all remaining Kotlin files
# are compiled together and executed once. Derive both steps from the same list.
special_suites=(
    verify_section_c_closure
    verify_local_read_queries
    verify_attendance_layers
    verify_account_reporting_layers
    verify_rbac_repository
    verify_db_corruption_policy
    verify_employee_import_layers
    verify_backup_audit_layers
    verify_home_viewmodel
    verify_monthly_viewmodel
    verify_daily_viewmodel
    verify_correction_viewmodel
    verify_personnel_viewmodel
    verify_catalog_viewmodel
    verify_reporting_viewmodels
    verify_excel_import_viewmodel
    verify_users_viewmodel
    verify_notifications_viewmodel
    verify_audit_viewmodel
    verify_backup_viewmodel
    verify_settings_viewmodel
    verify_lifecycle_task_queue
    verify_read_task_executor
    verify_login_coordinator
    verify_dialog_states
    verify_guarded_file_transfer
)
host_sources=()
for test in tests/verify_*.kt; do
    name=$(basename "$test" .kt)
    skip=false
    for special in "${special_suites[@]}"; do
        if [[ "$name" == "$special" ]]; then skip=true; break; fi
    done
    if [[ "$skip" == false ]]; then host_sources+=("$test"); fi
done
# Reuse the complete foundation rather than compiling a partial set of its dependencies.
kotlinc -classpath "$TMP_DIR/foundation.jar" -Xfriend-paths="$TMP_DIR/foundation.jar" tests/kotlin_d_stubs/*.kt \
  "$D/util/ExcelHelper.kt" "$D"/ui/state/{TabStateStore,DailySelectionPolicy,MonthlyScrollPolicy}.kt \
  "${host_sources[@]}" -include-runtime -d "$TMP_DIR/host.jar"
for test in "${host_sources[@]}"; do
    name=$(basename "$test" .kt)
    printf '\n%s\n' "Running $name"
    class="${name^}Kt"
    case "$name" in
        verify_i_second|verify_section_d_excel) java -cp "$TMP_DIR/host.jar:$TMP_DIR/foundation.jar" "$class" "$TMP_DIR/$name.xlsx" ;;
        *) java -cp "$TMP_DIR/host.jar:$TMP_DIR/foundation.jar" "$class" ;;
    esac
    mark_suite "$name"
done
kotlinc tests/kotlin_stubs/{AndroidContent,AndroidPackageInfo,AndroidDb,AndroidSqlite,AndroidValues}.kt \
  "$D/model/Models.kt" "$D/data/local/RepositoryReadQueries.kt" "$D/data/local/RepositoryRowMappers.kt" \
  tests/verify_local_read_queries.kt -include-runtime -d "$TMP_DIR/read-queries.jar"
java -jar "$TMP_DIR/read-queries.jar"
mark_suite verify_local_read_queries
kotlinc tests/rollover_stubs/*.kt "$D"/model/Models.kt "$D"/util/{DateUtils,RolloverScheduler,AppDiagnostics}.kt \
    tests/verify_section_c_closure.kt -include-runtime -d "$TMP_DIR/alarm.jar"
java -jar "$TMP_DIR/alarm.jar"
mark_suite verify_section_c_closure
kotlinc tests/daily_job_stubs/*.kt "$D/util/DailyBackupJob.kt" "$D/util/ReadTaskExecutor.kt" "$D/util/AppDiagnostics.kt" -include-runtime -d "$TMP_DIR/daily-job.jar"
java -jar "$TMP_DIR/daily-job.jar"
# CI-06: same real coroutine library, identical ViewModel stub and exact union
# of the standalone script source sets. Each test still gets a separate JVM.
# The timing wrapper is a Bash function called kotlinc. command -v returns
# that function name rather than the installed executable; search PATH only.
KOTLIN_BIN=$(readlink -f "$(type -P kotlinc)")
COROUTINES_JAR="${COROUTINES_JAR:-$(dirname "$KOTLIN_BIN")/../lib/kotlinx-coroutines-core-jvm.jar}"
[[ -f "$COROUTINES_JAR" ]] || { echo 'Set COROUTINES_JAR to a real kotlinx-coroutines-core-jvm jar' >&2; exit 1; }
viewmodel_sources=(
    tests/verify_home_viewmodel.kt
    tests/verify_monthly_viewmodel.kt
    tests/verify_daily_viewmodel.kt
    tests/verify_correction_viewmodel.kt
    tests/verify_personnel_viewmodel.kt
    tests/verify_catalog_viewmodel.kt
    tests/verify_reporting_viewmodels.kt
    tests/verify_excel_import_viewmodel.kt
    tests/verify_users_viewmodel.kt
    tests/verify_notifications_viewmodel.kt
    tests/verify_audit_viewmodel.kt
    tests/verify_backup_viewmodel.kt
    tests/verify_settings_viewmodel.kt
)
kotlinc -classpath "$COROUTINES_JAR" tests/home_vm_stubs/ViewModel.kt "$D"/model/*.kt \
  "$D"/ui/state/{HomeViewModel,MonthlyRosterViewModel,TabStateStore,DailyAttendanceViewModel,DailySelectionPolicy,CorrectionViewModel,PersonnelViewModel,CatalogViewModel,ReportsViewModel,CalendarAnalyticsViewModel,ExcelImportViewModel,UsersViewModel,NotificationsViewModel,AuditLogViewModel,BackupViewModel,SettingsViewModel}.kt \
  "$D"/util/{DateUtils,QuickAttendanceParser,AlertPresentationPolicy}.kt \
  "${viewmodel_sources[@]}" -include-runtime -d "$TMP_DIR/viewmodels.jar"
for test in "${viewmodel_sources[@]}"; do
    name=$(basename "$test" .kt)
    printf '\n%s\n' "Running $name"
    java -cp "$TMP_DIR/viewmodels.jar:$COROUTINES_JAR" "${name^}Kt"
    mark_suite "$name"
done
# CI-07: independent compilations use separate jars and coverage logs.
(
    completed="$TMP_DIR/standalone-suites-left.completed"
    : > "$completed"
bash tests/verify_lifecycle_task_queue.sh
mark_suite verify_lifecycle_task_queue
bash tests/verify_read_task_executor.sh
mark_suite verify_read_task_executor
) > "$TMP_DIR/standalone-suites-left.log" 2>&1 &
left_pid=$!
(
    completed="$TMP_DIR/standalone-suites-right.completed"
    : > "$completed"
bash tests/verify_login_coordinator.sh
mark_suite verify_login_coordinator
bash tests/verify_dialog_states.sh
mark_suite verify_dialog_states
bash tests/verify_guarded_file_transfer.sh
mark_suite verify_guarded_file_transfer
) > "$TMP_DIR/standalone-suites-right.log" 2>&1 &
right_pid=$!
finish_pair "$left_pid" "$right_pid" standalone-suites
# Maximum-size archive fingerprint must fit in a deliberately constrained JVM heap.
kotlinc -classpath "$TMP_DIR/foundation.jar" -Xfriend-paths="$TMP_DIR/foundation.jar" tests/benchmark_backup_digest.kt -include-runtime -d "$TMP_DIR/digest-memory.jar"
java -Xmx32m -cp "$TMP_DIR/digest-memory.jar:$TMP_DIR/foundation.jar" Benchmark_backup_digestKt
python3 tests/check_host_coverage.py "$completed"
printf '\n%s\n' 'All host suites completed. Android build and instrumentation are separate acceptance gates.'
\n'"CI_CASE_TIMING kotlin-$label %3R seconds"
    fi
    time command java "$@"
}
bash() {
    local TIMEFORMAT="CI_TIMING ${1##*/} %3R seconds"
    time command bash "$@"
}
python3() {
    local TIMEFORMAT="CI_TIMING python-${1##*/} %3R seconds"
    time command python3 "$@"
}
python3 -m unittest discover -s tests -p 'verify_*.py' -v
D=app/src/main/java/com/altamam/app
TMP_DIR=$(mktemp -d)
trap 'rm -rf "$TMP_DIR"' EXIT
# Record only suites that actually return success.
completed="$TMP_DIR/completed.txt"
mark_suite() { printf '%s\n' "$1" >> "$completed"; }
# At most two independent workers. Wait for both even when the first fails;
# publish their coverage records only if both complete successfully.
finish_pair() {
    local left=$1 right=$2 prefix=$3 left_rc=0 right_rc=0
    wait "$left" || left_rc=$?
    wait "$right" || right_rc=$?
    cat "$TMP_DIR/$prefix-left.log" "$TMP_DIR/$prefix-right.log"
    if (( left_rc != 0 || right_rc != 0 )); then
        printf 'FAIL: parallel host group %s (left=%s right=%s)\n' "$prefix" "$left_rc" "$right_rc" >&2
        return 1
    fi
    cat "$TMP_DIR/$prefix-left.completed" "$TMP_DIR/$prefix-right.completed" >> "$completed"
}

kotlinc tests/kotlin_stubs/{AndroidContent,AndroidPackageInfo,AndroidBase64,AndroidOsClock,AndroidKeystore,AndroidDb,AndroidSqlite,AndroidValues,AndroidJson,AppFake}.kt \
  "$D"/data/AlTamamRepository*.kt "$D"/data/local/*.kt "$D"/model/*.kt "$D"/security/*.kt \
  "$D"/util/{DateUtils,MonthlyShiftPolicy,AttendanceCorrectionRules,DailyRolloverRules,AttendanceGapAnalyzer,AlertPresentationPolicy,QuickAttendanceParser,EmployeeImportPlanner,PdfStatusStyle,ReportDateRanges,PdfEmployeePagination,ExportPresentation}.kt \
  -d "$TMP_DIR/foundation.jar"
printf '%s\n' 'Kotlin compilation with test-only Android stubs passed; not an APK build.'
# CI-07: independent compilations use separate jars and coverage logs.
(
    completed="$TMP_DIR/foundation-suites-left.completed"
    : > "$completed"
kotlinc -classpath "$TMP_DIR/foundation.jar" -Xfriend-paths="$TMP_DIR/foundation.jar" tests/verify_attendance_layers.kt -include-runtime -d "$TMP_DIR/attendance-layers.jar"
java -cp "$TMP_DIR/attendance-layers.jar:$TMP_DIR/foundation.jar" Verify_attendance_layersKt
mark_suite verify_attendance_layers
kotlinc -classpath "$TMP_DIR/foundation.jar" -Xfriend-paths="$TMP_DIR/foundation.jar" tests/verify_account_reporting_layers.kt -include-runtime -d "$TMP_DIR/account-reporting.jar"
java -cp "$TMP_DIR/account-reporting.jar:$TMP_DIR/foundation.jar" Verify_account_reporting_layersKt
mark_suite verify_account_reporting_layers
kotlinc -classpath "$TMP_DIR/foundation.jar" tests/verify_rbac_repository.kt -include-runtime -d "$TMP_DIR/rbac.jar"
java -cp "$TMP_DIR/rbac.jar:$TMP_DIR/foundation.jar" Verify_rbac_repositoryKt
mark_suite verify_rbac_repository
) > "$TMP_DIR/foundation-suites-left.log" 2>&1 &
left_pid=$!
(
    completed="$TMP_DIR/foundation-suites-right.completed"
    : > "$completed"
kotlinc -classpath "$TMP_DIR/foundation.jar" -Xfriend-paths="$TMP_DIR/foundation.jar" tests/verify_employee_import_layers.kt -include-runtime -d "$TMP_DIR/employee-import.jar"
java -cp "$TMP_DIR/employee-import.jar:$TMP_DIR/foundation.jar" Verify_employee_import_layersKt
mark_suite verify_employee_import_layers
kotlinc -classpath "$TMP_DIR/foundation.jar" -Xfriend-paths="$TMP_DIR/foundation.jar" tests/verify_backup_audit_layers.kt -include-runtime -d "$TMP_DIR/backup-audit.jar"
java -cp "$TMP_DIR/backup-audit.jar:$TMP_DIR/foundation.jar" Verify_backup_audit_layersKt
mark_suite verify_backup_audit_layers
kotlinc -classpath "$TMP_DIR/foundation.jar" -Xfriend-paths="$TMP_DIR/foundation.jar" tests/verify_db_corruption_policy.kt -include-runtime -d "$TMP_DIR/db-corruption.jar"
java -cp "$TMP_DIR/db-corruption.jar:$TMP_DIR/foundation.jar" Verify_db_corruption_policyKt
mark_suite verify_db_corruption_policy
) > "$TMP_DIR/foundation-suites-right.log" 2>&1 &
right_pid=$!
finish_pair "$left_pid" "$right_pid" foundation-suites
bash tests/verify_backup_activity_compile.sh "$TMP_DIR/foundation.jar" "$TMP_DIR/backup-ui.jar"
printf '%s\n' 'Backup and audit activity compilation with typed Android test stubs passed. Compose screens require the real Gradle build.'
# Special suites have their own classpath or runner; all remaining Kotlin files
# are compiled together and executed once. Derive both steps from the same list.
special_suites=(
    verify_section_c_closure
    verify_local_read_queries
    verify_attendance_layers
    verify_account_reporting_layers
    verify_rbac_repository
    verify_db_corruption_policy
    verify_employee_import_layers
    verify_backup_audit_layers
    verify_home_viewmodel
    verify_monthly_viewmodel
    verify_daily_viewmodel
    verify_correction_viewmodel
    verify_personnel_viewmodel
    verify_catalog_viewmodel
    verify_reporting_viewmodels
    verify_excel_import_viewmodel
    verify_users_viewmodel
    verify_notifications_viewmodel
    verify_audit_viewmodel
    verify_backup_viewmodel
    verify_settings_viewmodel
    verify_lifecycle_task_queue
    verify_read_task_executor
    verify_login_coordinator
    verify_dialog_states
    verify_guarded_file_transfer
)
host_sources=()
for test in tests/verify_*.kt; do
    name=$(basename "$test" .kt)
    skip=false
    for special in "${special_suites[@]}"; do
        if [[ "$name" == "$special" ]]; then skip=true; break; fi
    done
    if [[ "$skip" == false ]]; then host_sources+=("$test"); fi
done
# Reuse the complete foundation rather than compiling a partial set of its dependencies.
kotlinc -classpath "$TMP_DIR/foundation.jar" -Xfriend-paths="$TMP_DIR/foundation.jar" tests/kotlin_d_stubs/*.kt \
  "$D/util/ExcelHelper.kt" "$D"/ui/state/{TabStateStore,DailySelectionPolicy,MonthlyScrollPolicy}.kt \
  "${host_sources[@]}" -include-runtime -d "$TMP_DIR/host.jar"
for test in "${host_sources[@]}"; do
    name=$(basename "$test" .kt)
    printf '\n%s\n' "Running $name"
    class="${name^}Kt"
    case "$name" in
        verify_i_second|verify_section_d_excel) java -cp "$TMP_DIR/host.jar:$TMP_DIR/foundation.jar" "$class" "$TMP_DIR/$name.xlsx" ;;
        *) java -cp "$TMP_DIR/host.jar:$TMP_DIR/foundation.jar" "$class" ;;
    esac
    mark_suite "$name"
done
kotlinc tests/kotlin_stubs/{AndroidContent,AndroidPackageInfo,AndroidDb,AndroidSqlite,AndroidValues}.kt \
  "$D/model/Models.kt" "$D/data/local/RepositoryReadQueries.kt" "$D/data/local/RepositoryRowMappers.kt" \
  tests/verify_local_read_queries.kt -include-runtime -d "$TMP_DIR/read-queries.jar"
java -jar "$TMP_DIR/read-queries.jar"
mark_suite verify_local_read_queries
kotlinc tests/rollover_stubs/*.kt "$D"/model/Models.kt "$D"/util/{DateUtils,RolloverScheduler,AppDiagnostics}.kt \
    tests/verify_section_c_closure.kt -include-runtime -d "$TMP_DIR/alarm.jar"
java -jar "$TMP_DIR/alarm.jar"
mark_suite verify_section_c_closure
kotlinc tests/daily_job_stubs/*.kt "$D/util/DailyBackupJob.kt" "$D/util/ReadTaskExecutor.kt" "$D/util/AppDiagnostics.kt" -include-runtime -d "$TMP_DIR/daily-job.jar"
java -jar "$TMP_DIR/daily-job.jar"
# CI-06: same real coroutine library, identical ViewModel stub and exact union
# of the standalone script source sets. Each test still gets a separate JVM.
# The timing wrapper is a Bash function called kotlinc. command -v returns
# that function name rather than the installed executable; search PATH only.
KOTLIN_BIN=$(readlink -f "$(type -P kotlinc)")
COROUTINES_JAR="${COROUTINES_JAR:-$(dirname "$KOTLIN_BIN")/../lib/kotlinx-coroutines-core-jvm.jar}"
[[ -f "$COROUTINES_JAR" ]] || { echo 'Set COROUTINES_JAR to a real kotlinx-coroutines-core-jvm jar' >&2; exit 1; }
viewmodel_sources=(
    tests/verify_home_viewmodel.kt
    tests/verify_monthly_viewmodel.kt
    tests/verify_daily_viewmodel.kt
    tests/verify_correction_viewmodel.kt
    tests/verify_personnel_viewmodel.kt
    tests/verify_catalog_viewmodel.kt
    tests/verify_reporting_viewmodels.kt
    tests/verify_excel_import_viewmodel.kt
    tests/verify_users_viewmodel.kt
    tests/verify_notifications_viewmodel.kt
    tests/verify_audit_viewmodel.kt
    tests/verify_backup_viewmodel.kt
    tests/verify_settings_viewmodel.kt
)
kotlinc -classpath "$COROUTINES_JAR" tests/home_vm_stubs/ViewModel.kt "$D"/model/*.kt \
  "$D"/ui/state/{HomeViewModel,MonthlyRosterViewModel,TabStateStore,DailyAttendanceViewModel,DailySelectionPolicy,CorrectionViewModel,PersonnelViewModel,CatalogViewModel,ReportsViewModel,CalendarAnalyticsViewModel,ExcelImportViewModel,UsersViewModel,NotificationsViewModel,AuditLogViewModel,BackupViewModel,SettingsViewModel}.kt \
  "$D"/util/{DateUtils,QuickAttendanceParser,AlertPresentationPolicy}.kt \
  "${viewmodel_sources[@]}" -include-runtime -d "$TMP_DIR/viewmodels.jar"
for test in "${viewmodel_sources[@]}"; do
    name=$(basename "$test" .kt)
    printf '\n%s\n' "Running $name"
    java -cp "$TMP_DIR/viewmodels.jar:$COROUTINES_JAR" "${name^}Kt"
    mark_suite "$name"
done
# CI-07: independent compilations use separate jars and coverage logs.
(
    completed="$TMP_DIR/standalone-suites-left.completed"
    : > "$completed"
bash tests/verify_lifecycle_task_queue.sh
mark_suite verify_lifecycle_task_queue
bash tests/verify_read_task_executor.sh
mark_suite verify_read_task_executor
) > "$TMP_DIR/standalone-suites-left.log" 2>&1 &
left_pid=$!
(
    completed="$TMP_DIR/standalone-suites-right.completed"
    : > "$completed"
bash tests/verify_login_coordinator.sh
mark_suite verify_login_coordinator
bash tests/verify_dialog_states.sh
mark_suite verify_dialog_states
bash tests/verify_guarded_file_transfer.sh
mark_suite verify_guarded_file_transfer
) > "$TMP_DIR/standalone-suites-right.log" 2>&1 &
right_pid=$!
finish_pair "$left_pid" "$right_pid" standalone-suites
# Maximum-size archive fingerprint must fit in a deliberately constrained JVM heap.
kotlinc -classpath "$TMP_DIR/foundation.jar" -Xfriend-paths="$TMP_DIR/foundation.jar" tests/benchmark_backup_digest.kt -include-runtime -d "$TMP_DIR/digest-memory.jar"
java -Xmx32m -cp "$TMP_DIR/digest-memory.jar:$TMP_DIR/foundation.jar" Benchmark_backup_digestKt
python3 tests/check_host_coverage.py "$completed"
printf '\n%s\n' 'All host suites completed. Android build and instrumentation are separate acceptance gates.'
