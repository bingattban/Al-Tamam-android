#!/usr/bin/env bash
# Run only on a disposable Linux test host; never targets hosted Supabase.
set -euo pipefail
cd "$(dirname "$0")/.."
if (( $# > 1 )); then
    printf '%s\n' 'Usage: bash tests/run_cloud_acceptance.sh [python3 executable]' >&2
    exit 2
fi
python_bin="${1:-python3}"
if [[ $(id -u) == 0 ]]; then
    printf '%s\n' 'Cloud acceptance requires an unprivileged Unix user.' >&2
    exit 1
fi
log=$(mktemp)
trap 'rm -f -- "$log"' EXIT
TIMEFORMAT='CI_TIMING cloud-python %3R seconds'
time "$python_bin" -m unittest discover -s tests -p 'verify_*.py' -v
TIMEFORMAT='CI_TIMING cloud-postgres %3R seconds'
time "$python_bin" tests/run_cloud_sql_checks.py --with-gateway 2>&1 | tee "$log"
for marker in \
    'PASS: 11 schema files and 11 SQL fixture suites' \
    'PASS: real gateway normal/override, commit failure, rollback, contention and replay'; do
    if [[ $(grep -Fxc -- "$marker" "$log" || true) != 1 ]]; then
        printf 'Cloud acceptance incomplete: missing or repeated marker: %s\n' "$marker" >&2
        exit 1
    fi
done
printf '%s\n' 'PASS: Cloud acceptance (host + real PostgreSQL gateway)'
