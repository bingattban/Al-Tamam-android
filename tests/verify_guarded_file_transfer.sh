#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
TMP=$(mktemp -d)
trap 'rm -rf "$TMP"' EXIT
kotlinc app/src/main/java/com/altamam/app/util/GuardedFileTransfer.kt tests/verify_guarded_file_transfer.kt -include-runtime -d "$TMP/transfer.jar"
java -jar "$TMP/transfer.jar"
