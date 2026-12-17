"""Bind offline operator observations to a verified CI or locally signed Pilot APK.

The expected source and ZIP digest must come from independent trusted CI
evidence. This does not verify physical phone observations or authorize use.
"""
import argparse
import json
import hmac
import re
import subprocess
import tempfile
from pathlib import Path
import sys
import zipfile

from cloud_pilot_verify_artifact import MAX_APK, digest, verify
from cloud_pilot_signer_fingerprint import fingerprint
from review_cloud_pilot_signed_delivery import check
from review_cloud_pilot_phone_observations import MAX_BYTES, review, template, unique_object
from sign_cloud_pilot_locally import PACKAGE, check_pilot_identity, run

LOCAL_APK = "Al-Tamam-Cloud-Pilot-local-signed.apk"


def verified_local_digest(args):
    """Bind the operator checklist to the exact separately pinned signed APK."""
    pins = (args.expected_original_signer_sha256, args.expected_local_signer_sha256,
            args.expected_local_apk_sha256)
    if not all(re.fullmatch(r"[0-9a-f]{64}", pin) for pin in pins):
        raise ValueError("invalid local delivery pins")
    if pins[0] == pins[1] or not args.android_sdk.is_absolute():
        raise ValueError("independent local signer and trusted SDK required")
    original = check(args.archive, args.expected_source, args.expected_archive_sha256,
                     pins[0], args.android_sdk)
    directory = args.local_delivery
    with (directory / "LOCAL_PILOT_SIGNING.json").open("rb") as stream:
        raw = stream.read(MAX_BYTES + 1)
    if not 0 < len(raw) <= MAX_BYTES:
        raise ValueError("invalid signing record size")
    record = json.loads(raw.decode("utf-8"), object_pairs_hook=unique_object)
    expected = {"schema": 1, "package": PACKAGE, "source_commit": args.expected_source,
                "original_archive_sha256": args.expected_archive_sha256,
                "original_apk_sha256": original["apk_sha256"],
                "original_signer_sha256": pins[0], "signed_apk_sha256": pins[2],
                "pilot_signer_sha256": pins[1], "scope": "private_local_pilot_only",
                "field_approved": False, "physical_upgrade_verified": False}
    if (record != expected or type(record["schema"]) is not int
            or record["field_approved"] is not False or record["physical_upgrade_verified"] is not False):
        raise ValueError("local signing record mismatch")
    sdk = args.android_sdk.resolve() / "build-tools" / "36.0.0"
    # Use one bounded private snapshot for byte identity and the SDK checks.
    with tempfile.TemporaryDirectory(prefix="altamam-local-phone-review-") as folder:
        apk = Path(folder) / LOCAL_APK
        count = 0
        with (directory / LOCAL_APK).open("rb") as source, apk.open("xb") as output:
            while True:
                block = source.read(65536)
                if not block:
                    break
                count += len(block)
                if count > MAX_APK:
                    raise ValueError("oversized signed APK")
                output.write(block)
        with apk.open("rb") as stream:
            actual, _ = digest(stream, MAX_APK)
        if not hmac.compare_digest(actual, pins[2]):
            raise ValueError("signed APK digest mismatch")
        actual_signer = fingerprint(run([sdk / "apksigner", "verify", "--print-certs", apk]).decode("utf-8"))
        if not hmac.compare_digest(actual_signer, pins[1]):
            raise ValueError("signed APK signer mismatch")
        check_pilot_identity(run([sdk / "aapt2", "dump", "badging", apk]).decode("utf-8"))
    return actual


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("archive", type=Path)
    parser.add_argument("--expected-source", required=True)
    parser.add_argument("--expected-archive-sha256", required=True)
    parser.add_argument("--local-delivery", type=Path)
    parser.add_argument("--expected-original-signer-sha256")
    parser.add_argument("--expected-local-signer-sha256")
    parser.add_argument("--expected-local-apk-sha256")
    parser.add_argument("--android-sdk", type=Path)
    group = parser.add_mutually_exclusive_group(required=True)
    group.add_argument("--template", action="store_true")
    group.add_argument("--report", type=Path)
    args = parser.parse_args(argv)
    try:
        # Mandatory independent ZIP digest; never infer trust from ZIP contents.
        local = (args.local_delivery, args.expected_original_signer_sha256,
                 args.expected_local_signer_sha256, args.expected_local_apk_sha256, args.android_sdk)
        if any(value is not None for value in local):
            if not all(value is not None for value in local):
                raise ValueError("all local signing arguments required")
            apk_digest = verified_local_digest(args)
        else:
            apk_digest = verify(args.archive, args.expected_source, args.expected_archive_sha256)
        if args.template:
            result = template(args.expected_source, apk_digest)
        else:
            with args.report.open("rb") as stream:
                result = review(stream.read(MAX_BYTES + 1), args.expected_source, apk_digest)
    except (OSError, ValueError, RuntimeError, zipfile.BadZipFile, NotImplementedError,
            EOFError, RecursionError, subprocess.SubprocessError):
        print("Invalid Cloud Pilot delivery or phone checklist.", file=sys.stderr)
        return 2
    print(json.dumps(result, sort_keys=True, indent=2))
    return 0 if args.template or result["status"] == "operator_report_complete" else 1


if __name__ == "__main__":
    raise SystemExit(main())
