#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
TMP=$(mktemp -d)
trap 'rm -rf "$TMP"' EXIT
kotlinc app/src/main/java/com/altamam/app/util/LifecycleTaskQueue.kt tests/verify_lifecycle_task_queue.kt -include-runtime -d "$TMP/queue.jar"
java -jar "$TMP/queue.jar"
