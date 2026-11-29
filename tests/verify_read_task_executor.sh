#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
TMP=$(mktemp -d)
trap 'rm -rf "$TMP"' EXIT
kotlinc app/src/main/java/com/altamam/app/util/ReadTaskExecutor.kt tests/verify_read_task_executor.kt -include-runtime -d "$TMP/read-pool.jar"
java -jar "$TMP/read-pool.jar"
