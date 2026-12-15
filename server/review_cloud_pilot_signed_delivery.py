"""Offline check of the actual Cloud Pilot APK against trusted CI evidence.

Requires Android SDK build-tools 36.0.0. Does not install, contact a server,
or approve a field release. The expected digests must be independently trusted.
"""
import argparse
import hmac
import json
from pathlib import Path
import re
import subprocess
import sys
import tempfile
import zipfile

from cloud_pilot_verify_artifact import APK, MAX_APK, verify
from cloud_pilot_signer_fingerprint import fingerprint, MAX_REPORT


def check(archive, source, archive_digest, expected_signer, sdk):
    if not re.fullmatch(r"[0-9a-f]{64}", expected_signer):
        raise ValueError("invalid expected signer")
    apk_digest = verify(archive, source, archive_digest)
    # Only the fixed APK member is copied; never extract arbitrary archive paths.
    # Rehash the exact temporary bytes before invoking the trusted SDK tool.
    from cloud_pilot_verify_artifact import digest
    tool = Path(sdk).resolve() / "build-tools" / "36.0.0" / "apksigner"
    if not tool.is_file():
        raise ValueError("missing trusted SDK tool")
    with tempfile.TemporaryDirectory(prefix="altamam-pilot-signature-") as directory:
        apk = Path(directory) / APK
        with zipfile.ZipFile(archive) as bundle, bundle.open(APK) as stream, apk.open("xb") as output:
            count = 0
            while True:
                chunk = stream.read(65536)
                if not chunk:
                    break
                count += len(chunk)
                if count > MAX_APK:
                    raise ValueError("oversized APK")
                output.write(chunk)
        with apk.open("rb") as stream:
            actual, _ = digest(stream, MAX_APK)
        if not hmac.compare_digest(actual, apk_digest):
            raise ValueError("APK changed after ZIP verification")
        # Capture to private temporary files, not stdout/stderr or the repository.
        with tempfile.TemporaryFile() as report:
            result = subprocess.run([str(tool), "verify", "--print-certs", str(apk)],
                                    stdout=report, stderr=subprocess.DEVNULL,
                                    stdin=subprocess.DEVNULL, timeout=60, check=False)
            if result.returncode != 0:
                raise ValueError("APK signature rejected")
            report.seek(0)
            raw = report.read(MAX_REPORT + 1)
            if len(raw) > MAX_REPORT:
                raise ValueError("oversized signer report")
        actual_signer = fingerprint(raw.decode("utf-8"))
        if not hmac.compare_digest(actual_signer, expected_signer):
            raise ValueError("signer mismatch")
    return {"status": "pilot_delivery_signature_match", "source_commit": source,
            "apk_sha256": apk_digest, "signer_cert_sha256": actual_signer,
            "independent_phone_evidence_verified": False, "field_approved": False}


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("archive", type=Path)
    parser.add_argument("--expected-source", required=True)
    parser.add_argument("--expected-archive-sha256", required=True)
    parser.add_argument("--expected-signer-sha256", required=True)
    parser.add_argument("--android-sdk", type=Path, required=True)
    args = parser.parse_args(argv)
    try:
        result = check(args.archive, args.expected_source, args.expected_archive_sha256,
                       args.expected_signer_sha256, args.android_sdk)
    except (OSError, ValueError, RuntimeError, zipfile.BadZipFile, NotImplementedError,
            EOFError, subprocess.SubprocessError):
        print("CLOUD_PILOT_OFFLINE_SIGNATURE_REJECTED", file=sys.stderr)
        return 1
    print(json.dumps(result, sort_keys=True, indent=2))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
