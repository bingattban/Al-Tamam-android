"""Read-only upgrade preflight for two accepted field delivery directories.

Expected source/run/attempt/version/hash values must come from separately
reviewed successful CI runs; the certificate pin must come from independent
signer enrollment. Neither is learned from the delivery directories.
"""
import argparse
import json
from pathlib import Path
import re
import subprocess
import sys

from check_field_upgrade_preflight import compare
from field_apk_delivery_identity import IDENTITY_NAME, describe, file_at


def unique_object(pairs):
    result = {}
    for key, value in pairs:
        if key in result:
            raise ValueError("duplicate JSON key")
        result[key] = value
    return result


def read_identity(root):
    path = file_at(root, IDENTITY_NAME)
    with path.open("rb") as stream:
        data = stream.read(8193)
    if len(data) > 8192:
        raise ValueError("oversized delivery identity")
    record = json.loads(data.decode("utf-8"), object_pairs_hook=unique_object)
    if not isinstance(record, dict):
        raise ValueError("invalid delivery identity")
    return record


def verify_delivery(root, tools, expected, trusted):
    source, run, attempt, version, sha256 = expected
    if not re.fullmatch(r"[0-9a-f]{64}", sha256):
        raise ValueError("invalid independently reviewed APK digest")
    if not re.fullmatch(r"[0-9a-fA-F]{64}", trusted):
        raise ValueError("invalid independent signer pin")
    recorded = read_identity(root)
    actual = describe(root, tools, source, run, attempt, version)
    # Strict canonical comparison also rejects JSON booleans used as integers.
    if json.dumps(recorded, sort_keys=True) != json.dumps(actual, sort_keys=True):
        raise ValueError("delivery identity mismatch")
    if actual["apk_sha256"] != sha256:
        raise ValueError("APK does not match separately reviewed CI digest")
    if actual["observed_signer_sha256"] != trusted.lower():
        raise ValueError("APK does not match independently trusted field certificate")
    return actual


def verify_upgrade(previous, candidate, tools, previous_expected, candidate_expected, trusted):
    old = verify_delivery(previous, tools, previous_expected, trusted)
    new = verify_delivery(candidate, tools, candidate_expected, trusted)
    if int(new["workflow_run_id"]) <= int(old["workflow_run_id"]):
        raise ValueError("candidate run must be newer")
    return compare((old["version_code"], old["observed_signer_sha256"]),
                   (new["version_code"], new["observed_signer_sha256"]), trusted)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("previous", type=Path)
    parser.add_argument("candidate", type=Path)
    parser.add_argument("--build-tools", type=Path, required=True)
    parser.add_argument("--previous-expected", nargs=5, required=True,
                        metavar=("SOURCE", "RUN", "ATTEMPT", "VERSION", "SHA256"))
    parser.add_argument("--candidate-expected", nargs=5, required=True,
                        metavar=("SOURCE", "RUN", "ATTEMPT", "VERSION", "SHA256"))
    parser.add_argument("--trusted-sha256", required=True)
    args = parser.parse_args()
    try:
        old, new = verify_upgrade(args.previous, args.candidate, args.build_tools,
                                  args.previous_expected, args.candidate_expected,
                                  args.trusted_sha256)
    except (OSError, ValueError, KeyError, TypeError, subprocess.SubprocessError):
        print("BLOCKED: field delivery upgrade verification; preserve existing installation",
              file=sys.stderr)
        return 1
    print(f"PASS: reviewed field delivery upgrade identity {old} -> {new}; "
          "device/data acceptance still required")
    return 0


if __name__ == "__main__":
    sys.exit(main())
