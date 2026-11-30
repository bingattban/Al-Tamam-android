#!/usr/bin/env bash
# Host-only cross-language integration test; not an Android build.
set -euo pipefail
cd "$(dirname "$0")/.."
POSTGRES=0
if [[ $# -gt 0 ]]; then
  [[ $# -eq 1 && $1 == --postgres-rehearsal ]] || { echo 'Invalid arguments' >&2; exit 2; }
  POSTGRES=1
  python3 tests/run_migration_postgres_rehearsal.py --preflight-only
fi
D=app/src/main/java/com/altamam/app
TMP=$(mktemp -d)
trap 'rm -rf "$TMP"' EXIT
kotlinc -J-Xmx768m tests/kotlin_stubs/{AndroidOsClock,AndroidKeystore,AndroidContent,AndroidPackageInfo,AndroidDb,AndroidSqlite,AndroidValues,AndroidBase64}.kt \
  "$D"/model/Models.kt "$D"/util/{DateUtils,DailyRolloverRules}.kt \
  "$D"/security/{CloudMigrationPreflight,CloudProvisioningPolicy,SecurityUtils,BackupByteLimits}.kt \
  "$D"/data/local/Migration*.kt server/MigrationReviewWorker.kt server/MigrationRehearsalExport.kt \
  tests/verify_migration_*.kt tests/verify_cloud_migration_preflight.kt -d "$TMP/classes"
python3 tests/verify_migration_review_bridge.py kotlin -classpath "$TMP/classes" com.altamam.app.data.local.MigrationReviewWorker
for file in tests/verify_migration_*.kt tests/verify_cloud_migration_preflight.kt; do
  name=$(basename "$file" .kt)
  printf 'RUN %s\n' "$name"
  kotlin -classpath "$TMP/classes" "${name^}Kt"
done

if [[ $POSTGRES == 1 ]]; then
  python3 tests/run_migration_postgres_rehearsal.py -- kotlin -classpath "$TMP/classes" com.altamam.app.data.local.MigrationReviewWorker
fi
