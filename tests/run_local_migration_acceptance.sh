#!/usr/bin/env bash
# Local-only evidence for the synthetic migration PostgreSQL rehearsal.
set -euo pipefail
cd "$(dirname "$0")/.."
if (( $# != 0 )); then
    echo 'Usage: bash tests/run_local_migration_acceptance.sh' >&2
    exit 2
fi
umask 077
python_bin="${ALTAMAM_MIGRATION_PYTHON:-python3}"
export ALTAMAM_MIGRATION_PYTHON="$python_bin"
# Always keep unsigned evidence outside the project; never upload it automatically.
out=$(mktemp -d /tmp/altamam-migration-acceptance.XXXXXXXX)
printf 'Local evidence directory: %s\n' "$out"
trap 'rc=$?; printf "%s\n" "$rc" > "$out/exit-code.txt"' EXIT
"$python_bin" tests/acceptance_source_evidence.py capture "$out/source.json"
bash tests/run_migration_review_bridge.sh --postgres-rehearsal 2>&1 | tee "$out/migration.log"
"$python_bin" - "$out" <<'PYLOG'
import sys
from pathlib import Path
sys.path.insert(0, 'tests')
from review_local_acceptance_evidence import migration_logs_pass, read_file
try:
    valid = migration_logs_pass(read_file(Path(sys.argv[1]), 'migration.log').decode('utf-8'), Path.cwd())
except (OSError, ValueError):
    valid = False
if not valid:
    sys.exit('FAIL: incomplete or contradictory migration rehearsal evidence')
PYLOG
"$python_bin" tests/acceptance_source_evidence.py verify "$out/source.json"
printf '%s\n' 'PASS: local migration rehearsal evidence (unsigned, rollback only)'
