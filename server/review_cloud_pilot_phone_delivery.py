"""Bind offline operator observations to a verified Cloud Pilot delivery ZIP.

The expected source and ZIP digest must come from independent trusted CI
evidence. This does not verify physical phone observations or authorize use.
"""
import argparse
import json
from pathlib import Path
import sys
import zipfile

from cloud_pilot_verify_artifact import verify
from review_cloud_pilot_phone_observations import MAX_BYTES, review, template


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("archive", type=Path)
    parser.add_argument("--expected-source", required=True)
    parser.add_argument("--expected-archive-sha256", required=True)
    group = parser.add_mutually_exclusive_group(required=True)
    group.add_argument("--template", action="store_true")
    group.add_argument("--report", type=Path)
    args = parser.parse_args(argv)
    try:
        # Mandatory independent ZIP digest; never infer trust from ZIP contents.
        apk_digest = verify(args.archive, args.expected_source, args.expected_archive_sha256)
        if args.template:
            result = template(args.expected_source, apk_digest)
        else:
            with args.report.open("rb") as stream:
                result = review(stream.read(MAX_BYTES + 1), args.expected_source, apk_digest)
    except (OSError, ValueError, RuntimeError, zipfile.BadZipFile, NotImplementedError,
            EOFError, RecursionError):
        print("Invalid Cloud Pilot delivery or phone checklist.", file=sys.stderr)
        return 2
    print(json.dumps(result, sort_keys=True, indent=2))
    return 0 if args.template or result["status"] == "operator_report_complete" else 1


if __name__ == "__main__":
    raise SystemExit(main())
