"""Read-only preflight for two rolling local acceptance APKs; never installs them."""
import argparse
from pathlib import Path
import re
import subprocess
import sys

from check_field_apk_version import verify


def signer(text):
    rows = re.findall(r"^Signer #([0-9]+) certificate SHA-256 digest: ([0-9a-fA-F]{64})\s*$",
                      text, re.MULTILINE)
    counts = re.findall(r"^Number of signers: ([0-9]+)\s*$", text, re.MULTILINE)
    if counts != ["1"] or len(rows) != 1 or rows[0][0] != "1":
        raise ValueError("expected exactly one verified certificate")
    return rows[0][1].lower()


def inspect(apk, tools):
    if not apk.is_file() or apk.is_symlink() or not apk.stat().st_size:
        raise ValueError("invalid APK input")
    def run(name, *args):
        result = subprocess.run([str(tools / name), *args, str(apk.resolve())],
                                check=True, capture_output=True, text=True, timeout=60)
        return result.stdout
    signature = signer(run("apksigner", "verify", "--verbose", "--print-certs"))
    badging = run("aapt", "dump", "badging")
    rows = [line for line in badging.splitlines() if line.startswith("package:")]
    if len(rows) != 1:
        raise ValueError("expected one package identity")
    versions = re.findall(r"(?<!\S)versionCode='([1-9][0-9]{0,9})'(?=\s|$)", rows[0])
    if len(versions) != 1:
        raise ValueError("expected one canonical version code")
    return verify(badging, int(versions[0])), signature


def compare(previous, candidate, trusted):
    if not re.fullmatch(r"[0-9a-fA-F]{64}", trusted):
        raise ValueError("invalid independently trusted certificate fingerprint")
    old_version, old_signer = previous
    new_version, new_signer = candidate
    if old_signer != trusted.lower() or new_signer != trusted.lower():
        raise ValueError("certificate mismatch; do not uninstall or upgrade")
    if not 2 <= old_version < new_version <= 2100000000:
        raise ValueError("candidate must have a strictly newer field version")
    return old_version, new_version


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("previous", type=Path)
    parser.add_argument("candidate", type=Path)
    parser.add_argument("--build-tools", type=Path, required=True)
    parser.add_argument("--trusted-sha256", required=True,
                        help="Certificate fingerprint obtained independently of these APKs")
    args = parser.parse_args()
    try:
        if not args.build_tools.is_absolute():
            raise ValueError("build-tools path must be absolute")
        old, new = compare(inspect(args.previous, args.build_tools),
                           inspect(args.candidate, args.build_tools),
                           args.trusted_sha256)
    except (OSError, ValueError, subprocess.SubprocessError):
        print("BLOCKED: field upgrade identity preflight; preserve existing installation", file=sys.stderr)
        return 1
    print(f"PASS: field APK identity preflight {old} -> {new}; device/data acceptance still required")
    return 0


if __name__ == "__main__":
    sys.exit(main())
