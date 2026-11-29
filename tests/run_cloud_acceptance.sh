#!/usr/bin/env bash
# Run only on a disposable Linux test host; never targets hosted Supabase.
set -euo pipefail
cd "$(dirname "$0")/.."
if (( $# > 2 )) || { (( $# == 2 )) && [[ "$2" != --parallel ]]; }; then
    printf '%s\n' 'Usage: bash tests/run_cloud_acceptance.sh [python3 executable] [--parallel]' >&2
    exit 2
fi
python_bin="${1:-python3}"
if [[ $(id -u) == 0 ]]; then
    printf '%s\n' 'Cloud acceptance requires an unprivileged Unix user.' >&2
    exit 1
fi
log=$(mktemp)
host_log=''
trap 'rm -f -- "$log" "${host_log:-}"' EXIT
run_host() {
    local TIMEFORMAT='CI_TIMING cloud-python %3R seconds'
    if [[ "${ALTAMAM_CI_CASE_TIMING:-0}" == 1 ]]; then
        time "$python_bin" -m unittest discover -s tests -p 'verify_*.py' -v --durations 0
    else
        time "$python_bin" -m unittest discover -s tests -p 'verify_*.py' -v
    fi
}
run_postgres() {
    local TIMEFORMAT='CI_TIMING cloud-postgres %3R seconds'
    time "$python_bin" tests/run_cloud_sql_checks.py --with-gateway 2>&1 | tee "$log"
}
if [[ "${2:-}" == --parallel ]]; then
    # A fresh private PostgreSQL cluster and source-only host suites share no
    # test database. Wait for both; neither result substitutes for the other.
    host_log=$(mktemp)
    run_host > "$host_log" 2>&1 &
    host_pid=$!
    run_postgres &
    postgres_pid=$!
    host_rc=0; postgres_rc=0
    wait "$host_pid" || host_rc=$?
    wait "$postgres_pid" || postgres_rc=$?
    cat "$host_log"
    if (( host_rc != 0 || postgres_rc != 0 )); then
        printf 'Cloud acceptance failed: host=%s postgres=%s\n' "$host_rc" "$postgres_rc" >&2
        exit 1
    fi
else
    run_host
    run_postgres
fi
for marker in \
    'PASS: 11 schema files and 11 SQL fixture suites' \
    'PASS: real gateway normal/override, commit failure, rollback, contention and replay'; do
    if [[ $(grep -Fxc -- "$marker" "$log" || true) != 1 ]]; then
        printf 'Cloud acceptance incomplete: missing or repeated marker: %s\n' "$marker" >&2
        exit 1
    fi
done
printf '%s\n' 'PASS: Cloud acceptance (host + real PostgreSQL gateway)'
