#!/usr/bin/env bash
# Build-only acceptance evidence. Does not install, sign or run instrumentation.
set -euo pipefail
cd "$(dirname "$0")/.."
usage() { printf '%s\n' 'Usage: bash tests/run_android_build_checks.sh debug|probe|normal|release [--offline]' >&2; exit 2; }
[[ $# -ge 1 && $# -le 2 ]] || usage
case "$1" in
    debug) probe=false ;;
    probe) probe=true ;;
    normal|release) probe=false ;;
    *) usage ;;
esac
build_mode=$1
args=(--console=plain)
# A versioned APK is only built by the isolated CI debug acceptance path.
if [[ -n "${CI_FIELD_VERSION:-}" ]]; then
    [[ "$1" == debug && "${CI:-}" == true && "${GITHUB_ACTIONS:-}" == true && $# -eq 1 &&
       "$CI_FIELD_VERSION" == "${GITHUB_RUN_NUMBER:-}" &&
       "$CI_FIELD_VERSION" =~ ^[1-9][0-9]{0,9}$ ]] ||
        { echo 'BLOCKED: invalid field preview version context' >&2; exit 2; }
    (( 10#$CI_FIELD_VERSION >= 2 && 10#$CI_FIELD_VERSION <= 2100000000 )) ||
        { echo 'BLOCKED: field preview version out of range' >&2; exit 2; }
    args+=("-PfieldPreviewVersion=$CI_FIELD_VERSION")
fi
cc_mode=false
reuse_mode=false
# Experimental options are strictly opt-in on manual isolated CI only.
if [[ "${CI:-}" == true && "${GITHUB_ACTIONS:-}" == true && "${GITHUB_EVENT_NAME:-}" == workflow_dispatch && "$1" == debug && $# -eq 1 ]]; then
    cc_mode=${CI_GRADLE_CONFIGURATION_CACHE:-false}
    reuse_mode=${CI_GRADLE_OFFLINE_AFTER_REPORTS:-false}
    for flag in "$cc_mode" "$reuse_mode"; do
        [[ "$flag" == true || "$flag" == false ]] || { echo 'Invalid Gradle experiment flag' >&2; exit 2; }
    done
fi
# CI caches Gradle dependencies, not prior task outputs or test results.
# A bounded tuning policy: select the larger heap only on a roomy Linux runner.
# Arguments are numbers (logical CPUs and available KiB); no machine identifiers.
# Balanced is opt-in on manual CI or the exact dedicated diagnostic workflow.
# The ordinary push/PR acceptance profile and local build modes are unchanged.
ci_balanced_allowed() {
    [[ "${GITHUB_EVENT_NAME:-}" == workflow_dispatch ]] ||
        [[ "${GITHUB_EVENT_NAME:-}" == push && "${CI_BUILD_BENCHMARK:-}" == true &&
           "${GITHUB_REF:-}" == refs/heads/ci-build-benchmark-balanced-129 &&
           "${GITHUB_WORKFLOW_REF:-}" == "${GITHUB_REPOSITORY:-}/.github/workflows/gradle-build-benchmark.yml@refs/heads/ci-build-benchmark-balanced-129" ]]
}
ci_gradle_profile() {
    local cpus=$1 available_kib=$2
    if [[ "$cpus" =~ ^[0-9]+$ && "$available_kib" =~ ^[0-9]+$ ]] &&
       (( cpus >= 4 && available_kib >= 10485760 )); then
        printf '%s\n' tuned
    else
        printf '%s\n' baseline
    fi
}

if [[ "${CI:-}" == true && "${GITHUB_ACTIONS:-}" == true ]]; then
    args+=(--no-build-cache --no-configuration-cache)
    # Only the isolated debug acceptance run is eligible. All other modes,
    # including normal/release/probe and phone IDE builds, retain their settings.
    if [[ "$1" == debug ]]; then
        case "${CI_GRADLE_PROFILE:-baseline}" in
            auto)
                cpus=$(nproc)
                available_kib=$(awk '/^MemAvailable:/ { print $2; exit }' /proc/meminfo)
                # Respect a tighter cgroup v2 memory budget when one is present.
                if [[ -r /sys/fs/cgroup/memory.max && -r /sys/fs/cgroup/memory.current ]]; then
                    limit=$(cat /sys/fs/cgroup/memory.max)
                    used=$(cat /sys/fs/cgroup/memory.current)
                    if [[ "$limit" =~ ^[0-9]+$ && "$used" =~ ^[0-9]+$ ]]; then
                        remaining=$(( (limit - used) / 1024 ))
                        if (( remaining < 0 )); then remaining=0; fi
                        if [[ "$available_kib" =~ ^[0-9]+$ ]] && (( remaining < available_kib )); then
                            available_kib=$remaining
                        fi
                    fi
                fi
                profile=$(ci_gradle_profile "$cpus" "$available_kib")
                printf 'CI_GRADLE_RESOURCES cpu=%s available_kib=%s profile=%s\n' "$cpus" "$available_kib" "$profile"
                if [[ "$profile" == tuned ]]; then
                    args+=('--max-workers=4' '-Dorg.gradle.jvmargs=-Xmx3072m -Dfile.encoding=UTF-8')
                fi
                ;;
            balanced)
                # Candidate: avoid CPU contention without changing task inventory.
                # Fall back to baseline if the host cannot safely run three workers.
                cpus=$(nproc)
                available_kib=$(awk '/^MemAvailable:/ { print $2; exit }' /proc/meminfo)
                if [[ -r /sys/fs/cgroup/memory.max && -r /sys/fs/cgroup/memory.current ]]; then
                    limit=$(cat /sys/fs/cgroup/memory.max)
                    used=$(cat /sys/fs/cgroup/memory.current)
                    if [[ "$limit" =~ ^[0-9]+$ && "$used" =~ ^[0-9]+$ ]]; then
                        remaining=$(( (limit - used) / 1024 ))
                        if (( remaining < 0 )); then remaining=0; fi
                        if [[ "$available_kib" =~ ^[0-9]+$ ]] && (( remaining < available_kib )); then
                            available_kib=$remaining
                        fi
                    fi
                fi
                profile=baseline
                if ci_balanced_allowed && [[ "$cpus" =~ ^[0-9]+$ && "$available_kib" =~ ^[0-9]+$ ]] &&
                    (( cpus >= 4 && available_kib >= 10485760 )); then
                    profile=balanced
                    args+=('--max-workers=3' '-Dorg.gradle.jvmargs=-Xmx3072m -Dfile.encoding=UTF-8')
                fi
                printf 'CI_GRADLE_RESOURCES cpu=%s available_kib=%s profile=%s\n' "$cpus" "$available_kib" "$profile"
                ;;
            baseline) printf '%s\n' 'CI_GRADLE_PROFILE: baseline' ;;
            *) printf '%s\n' 'Invalid CI_GRADLE_PROFILE; expected auto, baseline or balanced.' >&2; exit 2 ;;
        esac
    fi
fi
if [[ $# -eq 2 ]]; then
    [[ "$2" == --offline ]] || usage
    args+=(--offline)
fi
# Never execute in a workspace containing release signing configuration.
if [[ -e release.properties || -L release.properties ]]; then
    printf '%s\n' 'Use a disposable unsigned source workspace, without release.properties.' >&2
    exit 2
fi
# Android Studio/phone IDE may populate local.properties or supply SDK via environment.
if [[ -z "${ANDROID_HOME:-}" && -z "${ANDROID_SDK_ROOT:-}" && ! -f local.properties ]]; then
    printf '%s\n' 'BLOCKED: Android SDK location not configured. Use the IDE or configure the SDK first.' >&2
    exit 2
fi
# Verify the official bootstrap JAR and full distribution settings before Java runs.
python3 tests/check_build_integrity.py wrapper
# Logs remain outside the project; no environment dump or signing report.
log_dir=$(mktemp -d "${TMPDIR:-/tmp}/altamam-build.XXXXXXXX")
printf 'Build evidence directory: %s\n' "$log_dir"
run() {
    local label=$1; shift
    printf '\n== %s ==\n' "$label"
    local TIMEFORMAT="CI_TIMING gradle-$label %3R seconds"
    local attempt=1
    local -a retry_args=() task_args=("${args[@]}")
    if [[ "$label" == lint || "$label" == assemble ]]; then
        if [[ "$cc_mode" == true ]]; then
            task_args=()
            for arg in "${args[@]}"; do
                [[ "$arg" == --no-configuration-cache ]] || task_args+=("$arg")
            done
            task_args+=(--configuration-cache --configuration-cache-problems=fail)
        fi
        if [[ "$reuse_mode" == true ]]; then task_args+=(--offline); fi
    fi
    while :; do
    if time bash ./gradlew "${task_args[@]}" "${retry_args[@]}" "$@" 2>&1 | tee "$log_dir/$label-attempt-$attempt.log"; then
        # Gradle's dependency report may exit successfully despite unresolved entries.
        if [[ "$label" == *-dependencies ]] && grep -Eq '(^|[[:space:]])FAILED([[:space:]]|$)' "$log_dir/$label-attempt-$attempt.log"; then
            printf 'FAIL: %s contains unresolved dependencies; no build acceptance granted.\n' "$label" >&2
            return 1
        fi
        if [[ " $* " == *" :app:ciAcceptanceDependencies "* ]]; then
            for configuration in debugCompileClasspath debugRuntimeClasspath debugAndroidTestCompileClasspath debugAndroidTestRuntimeClasspath; do
                if [[ $(grep -Ec "^${configuration}([[:space:]]|$)" "$log_dir/$label-attempt-$attempt.log" || true) != 1 ]]; then
                    printf 'FAIL: missing or repeated dependency report: %s\n' "$configuration" >&2
                    return 1
                fi
            done
        fi
        if [[ " $* " == *" :app:ciReleaseDependencies "* ]]; then
            for configuration in releaseCompileClasspath releaseRuntimeClasspath; do
                if [[ $(grep -Ec "^${configuration}([[:space:]]|$)" "$log_dir/$label-attempt-$attempt.log" || true) != 1 ]]; then
                    printf 'FAIL: missing or repeated Release dependency report: %s\n' "$configuration" >&2
                    return 1
                fi
            done
        fi
        printf 'PASS: %s\n' "$label"
        return 0
    else
        # Only the exact external Maven rate-limit during Release Compose mapping
        # can retry assembly. Keep the same pinned dependencies and all gates.
        if [[ "$build_mode" == release && "$label" == assemble && "$attempt" -lt 3 &&
              "${CI:-}" == true && "${GITHUB_ACTIONS:-}" == true &&
              " ${args[*]} " != *" --offline "* ]] &&
           grep -Fq "Execution failed for task ':app:produceReleaseComposeMapping'" "$log_dir/$label-attempt-$attempt.log" &&
           grep -Fq 'Could not resolve all files for configuration' "$log_dir/$label-attempt-$attempt.log" &&
           grep -Eq "Could not (HEAD|GET) 'https://repo\\.maven\\.apache\\.org/maven2/[^']+'\\. Received status code 429 from server" "$log_dir/$label-attempt-$attempt.log"; then
            delay=$((30 * attempt))
            printf 'CI_RECOVERY: Release Maven HTTP 429; retry %s/2 after %ss (same pinned inputs).\n' "$attempt" "$delay" >&2
            sleep "$delay" || return 1
            attempt=$((attempt + 1))
            continue
        fi
        # Existing initial CI plugin-resolution recovery; never refresh after
        # test, lint, assembly, unresolved dependency report or offline failure.
        if [[ "$attempt" == 1 && "$label" == compile-dependencies &&
              "${CI:-}" == true && "${GITHUB_ACTIONS:-}" == true &&
              " ${args[*]} " != *" --offline "* ]] &&
           grep -Fq 'could not resolve plugin artifact '\''com.android.application:com.android.application.gradle.plugin:' "$log_dir/$label-attempt-$attempt.log"; then
            printf '%s\n' 'CI_RECOVERY: Android plugin resolution failed; one refresh of the same pinned dependencies.' >&2
            attempt=2
            retry_args=(--refresh-dependencies)
            continue
        fi
        printf 'FAIL: %s; no build acceptance granted.\n' "$label" >&2
        return 1
    fi
    done
}
printf 'CI_GRADLE_EXPERIMENT configuration_cache=%s offline_after_reports=%s\n' "$cc_mode" "$reuse_mode"
run toolchain --version
# Normal and release are build-only checks. Never run instrumentation against
# the real application ID. Release remains unsigned in this disposable workspace.
if [[ "$1" == normal || "$1" == release ]]; then
    variant=Debug
    configuration=debugRuntimeClasspath
    compile_configuration=debugCompileClasspath
    if [[ "$1" == release ]]; then
        variant=Release
        configuration=releaseRuntimeClasspath
        compile_configuration=releaseCompileClasspath
    fi
    # Only the CI unsigned Release review opts in. Keep the baseline local and
    # manual comparison path, all checks, and assembly in a separate invocation.
    if [[ "$1" == release && "${CI:-}" == true && "${GITHUB_ACTIONS:-}" == true &&
          "${CI_BATCH_RELEASE_CHECKS:-false}" == true && $# -eq 1 ]]; then
        printf '%s\n' 'CI_RELEASE_CHECK_MODE: batch'
        run compile-dependencies -PacceptanceSandbox=false -PsqlcipherProbe=false --init-script tests/ci_release_dependency_reports.gradle :app:ciReleaseDependencies
        run lint -PacceptanceSandbox=false -PsqlcipherProbe=false :app:compileReleaseKotlin :app:lintRelease
    else
        printf '%s\n' 'CI_RELEASE_CHECK_MODE: separate'
    run compile-dependencies -PacceptanceSandbox=false -PsqlcipherProbe=false :app:dependencies --configuration "$compile_configuration"
    run runtime-dependencies -PacceptanceSandbox=false -PsqlcipherProbe=false :app:dependencies --configuration "$configuration"
    run kotlin-compile -PacceptanceSandbox=false -PsqlcipherProbe=false ":app:compile${variant}Kotlin"
    run lint -PacceptanceSandbox=false -PsqlcipherProbe=false ":app:lint$variant"
    fi
    run assemble -PacceptanceSandbox=false -PsqlcipherProbe=false ":app:assemble$variant"
    printf 'Build commands passed for %s variant of com.altamam.app; signing, APK identity and device tests remain separate.\n' "$1"
    exit 0
fi
if [[ "$1" == debug && "${CI:-}" == true && "${GITHUB_ACTIONS:-}" == true && "${CI_BATCH_DEPENDENCIES:-false}" == true && $# -eq 1 ]]; then
    printf '%s\n' 'CI_DEPENDENCY_REPORT_MODE: batch'
    run compile-dependencies -PacceptanceSandbox=true "-PsqlcipherProbe=$probe" --init-script tests/ci_dependency_reports.gradle :app:ciAcceptanceDependencies
else
    printf '%s\n' 'CI_DEPENDENCY_REPORT_MODE: separate'
run compile-dependencies -PacceptanceSandbox=true "-PsqlcipherProbe=$probe" :app:dependencies --configuration debugCompileClasspath
run runtime-dependencies -PacceptanceSandbox=true "-PsqlcipherProbe=$probe" :app:dependencies --configuration debugRuntimeClasspath
run test-compile-dependencies -PacceptanceSandbox=true "-PsqlcipherProbe=$probe" :app:dependencies --configuration debugAndroidTestCompileClasspath
run test-dependencies -PacceptanceSandbox=true "-PsqlcipherProbe=$probe" :app:dependencies --configuration debugAndroidTestRuntimeClasspath
fi
# Keep all four dependency checks. Combine compile and lint only for the
# usual CI debug acceptance; assembly remains a separate success-gated call.
if [[ "$1" == debug ]]; then
    run lint -PacceptanceSandbox=true "-PsqlcipherProbe=$probe" :app:compileDebugKotlin :app:lintDebug
else
    run kotlin-compile -PacceptanceSandbox=true "-PsqlcipherProbe=$probe" :app:compileDebugKotlin
    run lint -PacceptanceSandbox=true "-PsqlcipherProbe=$probe" :app:lintDebug
fi
run assemble -PacceptanceSandbox=true "-PsqlcipherProbe=$probe" :app:assembleDebug :app:assembleDebugAndroidTest
printf '%s\n' 'Build commands passed for isolated com.altamam.app.acceptance; inspect dependency reports, APK and actual device tests separately.'
