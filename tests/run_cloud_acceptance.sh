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
umask 077
out=$(mktemp -d "${TMPDIR:-/tmp}/altamam-cloud-acceptance.XXXXXXXX")
printf 'Local evidence directory: %s\n' "$out"
trap 'rc=$?; printf "%s\n" "$rc" > "$out/exit-code.txt"' EXIT
python3 tests/acceptance_source_evidence.py capture "$out/source.json"
# Fail before the expensive host suite when the real database gate cannot run.
"$python_bin" tests/run_cloud_sql_checks.py --with-gateway --preflight-only 2>&1 | tee "$out/preflight.log"
"$python_bin" -m unittest discover -s tests -p 'verify_*.py' -v 2>&1 | tee "$out/host.log"
"$python_bin" tests/check_jwt_verifier.py 2>&1 | tee "$out/jwt.log"
log="$out/postgresql.log"
"$python_bin" tests/run_cloud_sql_checks.py --with-gateway 2>&1 | tee "$log"
# Use the same strict log checks during execution and subsequent evidence review.
python3 - "$out" <<'PYLOG'
import sys
from pathlib import Path
sys.path.insert(0, 'tests')
from review_local_acceptance_evidence import cloud_logs_pass, read_file
out = Path(sys.argv[1])
try:
    valid = cloud_logs_pass(*(read_file(out, name).decode('utf-8') for name in
                             ('host.log', 'jwt.log', 'postgresql.log')))
except (OSError, ValueError):
    valid = False
if not valid:
    sys.exit('FAIL: incomplete or contradictory cloud acceptance logs')
PYLOG
python3 tests/acceptance_source_evidence.py verify "$out/source.json"
printf '%s\n' 'PASS: Cloud acceptance (host + real PostgreSQL gateway)'
