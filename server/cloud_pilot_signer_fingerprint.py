"""Read the single signer fingerprint from successful apksigner verify output."""
import argparse
from pathlib import Path
import re
import sys

MAX_REPORT = 65536


def fingerprint(report):
    if type(report) is not str or len(report) > MAX_REPORT:
        raise ValueError("invalid signer report")
    rows = [line for line in report.splitlines()
            if re.match(r"^Signer #\d+ certificate SHA-256 digest:", line)]
    if len(rows) != 1:
        raise ValueError("expected exactly one signer")
    match = re.fullmatch(r"Signer #1 certificate SHA-256 digest: ([0-9a-f]{64})", rows[0])
    if not match:
        raise ValueError("invalid signer fingerprint")
    return match.group(1)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("report", type=Path)
    args = parser.parse_args()
    try:
        with args.report.open("rb") as stream:
            raw = stream.read(MAX_REPORT + 1)
        if len(raw) > MAX_REPORT:
            raise ValueError("oversized signer report")
        result = fingerprint(raw.decode("utf-8"))
    except (OSError, ValueError):
        print("CLOUD_PILOT_SIGNER_REPORT_REJECTED", file=sys.stderr)
        return 1
    print("CLOUD_PILOT_SIGNER_CERT_SHA256=" + result)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
