#!/usr/bin/env bash
# Download the exact artifact just uploaded; never fall back to a name or older run.
set -euo pipefail
cd "$(dirname "$0")/.."
: "${ARTIFACT_ID:?}" "${ARTIFACT_DIGEST:?}" "${GH_TOKEN:?}" "${GITHUB_REPOSITORY:?}" "${GITHUB_SHA:?}" "${DELIVERY_DIR:?}"
[[ "$ARTIFACT_ID" =~ ^[1-9][0-9]*$ ]]
[[ "$GITHUB_REPOSITORY" =~ ^[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+$ ]]
[[ "$GITHUB_SHA" =~ ^[0-9a-f]{40}$ ]]
expected_digest="${ARTIFACT_DIGEST#sha256:}"
[[ "$expected_digest" =~ ^[0-9a-f]{64}$ ]]
review=$(mktemp -d)
trap 'rm -rf -- "$review"' EXIT
archive="$review/download.zip"
url="https://api.github.com/repos/$GITHUB_REPOSITORY/actions/artifacts/$ARTIFACT_ID/zip"
downloaded=false
for attempt in 1 2 3 4; do
    rm -f -- "$archive"
    # No --location-trusted: curl does not forward Authorization to a different host.
    if curl --fail --silent --show-error --location --max-redirs 3 \
        --proto '=https' --proto-redir '=https' \
        --connect-timeout 15 --max-time 90 --max-filesize 135266304 \
        -H "Authorization: Bearer $GH_TOKEN" \
        -H 'Accept: application/vnd.github+json' \
        -H 'X-GitHub-Api-Version: 2022-11-28' \
        --output "$archive" "$url"; then
        downloaded=true
        break
    fi
    echo "Cloud Pilot artifact download attempt $attempt failed"
    if (( attempt < 4 )); then sleep "$((attempt * 5))"; fi
done
[[ "$downloaded" == true ]] || { echo 'Cloud Pilot artifact download exhausted'; exit 1; }
# Integrity failures are not transient downloads; fail without retry.
python3 server/cloud_pilot_verify_artifact.py "$archive" --expected-source "$GITHUB_SHA" --expected-archive-sha256 "$expected_digest"
# Only extract after strict name/type/size and digest validation.
python3 -m zipfile -e "$archive" "$review/files"
diff -r --no-dereference -- "$DELIVERY_DIR" "$review/files"
echo 'CLOUD_PILOT_PUBLISHED_CONTENT_MATCH'
