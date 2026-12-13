"""Describe the exact accepted local field APK without establishing signer trust."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import sys

from check_field_upgrade_preflight import inspect

APK_NAME = "Al-Tamam-V8-acceptance-debug.apk"
IDENTITY_NAME = "FIELD_APK_IDENTITY.json"


def file_at(root, name):
    path = root / name
    if path.is_symlink() or not path.is_file() or path.stat().st_size == 0:
        raise ValueError("missing or invalid delivery file")
    return path


def digest(path):
    h = hashlib.sha256()
    with path.open("rb") as stream:
        for block in iter(lambda: stream.read(1024 * 1024), b""):
            h.update(block)
    return h.hexdigest()


def describe(root, tools, source, run, attempt, version):
    if (not re.fullmatch(r"[0-9a-f]{40}", source)
            or not all(re.fullmatch(r"[1-9][0-9]{0,19}", v) for v in (run, attempt))
            or not re.fullmatch(r"[1-9][0-9]{0,9}", version)
            or not 2 <= int(version) <= 2100000000):
        raise ValueError("invalid delivery identity")
    if not tools.is_absolute() or not root.is_dir() or root.is_symlink():
        raise ValueError("invalid delivery directory or tool path")
    apk = file_at(root, APK_NAME)
    observed = digest(apk)
    if file_at(root, "SOURCE_COMMIT.txt").read_bytes() != (source + "\n").encode("ascii"):
        raise ValueError("source mismatch")
    if file_at(root, "SHA256SUMS.txt").read_bytes() != (observed + "  " + APK_NAME + "\n").encode("ascii"):
        raise ValueError("checksum manifest mismatch")
    actual_version, cert = inspect(apk, tools)
    if actual_version != int(version) or digest(apk) != observed:
        raise ValueError("field version or APK bytes changed")
    return {
        "schema": 1,
        "package": "com.altamam.app.acceptance",
        "version_code": actual_version,
        "version_name": f"1.0-field.{actual_version}",
        "apk_sha256": observed,
        "observed_signer_sha256": cert,
        "source_commit": source,
        "workflow_run_id": run,
        "workflow_run_attempt": attempt,
        "signer_trust": "not_established",
    }


def write_identity(root, record):
    # Never silently overwrite evidence from an earlier attempt.
    with (root / IDENTITY_NAME).open("x", encoding="utf-8") as stream:
        json.dump(record, stream, sort_keys=True, indent=2)
        stream.write("\n")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("directory", type=Path)
    parser.add_argument("--build-tools", type=Path, required=True)
    args = parser.parse_args()
    try:
        if os.environ.get("GITHUB_ACTIONS") != "true" or os.environ.get("CI") != "true":
            raise ValueError("CI delivery only")
        record = describe(args.directory, args.build_tools, os.environ["GITHUB_SHA"],
                          os.environ["GITHUB_RUN_ID"], os.environ["GITHUB_RUN_ATTEMPT"],
                          os.environ["GITHUB_RUN_NUMBER"])
        write_identity(args.directory, record)
    except (OSError, ValueError, KeyError, subprocess.SubprocessError):
        print("BLOCKED: field APK delivery identity", file=sys.stderr)
        return 1
    print("PASS: observed field APK delivery identity; signer trust not established")
    return 0


if __name__ == "__main__":
    sys.exit(main())
