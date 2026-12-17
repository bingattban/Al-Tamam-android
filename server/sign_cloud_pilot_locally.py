"""Re-sign a verified Cloud Pilot APK for a private, local rehearsal only.

Never generates keys, installs apps, changes application data, or publishes APKs.
Use an independently enrolled pilot certificate, distinct from production/local field keys.
"""
import argparse
import getpass
import hashlib
import hmac
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile
import zipfile

from cloud_pilot_signer_fingerprint import fingerprint
from cloud_pilot_verify_artifact import APK, MAX_APK, digest
from review_cloud_pilot_signed_delivery import check

ROOT = Path(__file__).resolve().parents[1]
PACKAGE = "com.altamam.app.cloudpilot"
STORE_ENV = "ALTAMAM_PRIVATE_PILOT_STORE_PASS"
KEY_ENV = "ALTAMAM_PRIVATE_PILOT_KEY_PASS"
FORBIDDEN_ENV = ("CI", "GITHUB_ACTIONS", "KEYSTORE_FILE", "KEYSTORE_PASSWORD",
                 "KEY_ALIAS", "KEY_PASSWORD", "KEYSTORE_BASE64", "ALTAMAM_SIGNED_RELEASE",
                 "ALTAMAM_FIELD_SIGNING", "ALTAMAM_FIELD_FIXTURE",
                 "ALTAMAM_FIELD_KEYSTORE_FILE", "ALTAMAM_FIELD_STORE_PASSWORD",
                 "ALTAMAM_FIELD_KEY_ALIAS", "ALTAMAM_FIELD_KEY_PASSWORD",
                 STORE_ENV, KEY_ENV)


def run(args, *, env=None, timeout=90):
    return subprocess.run([str(x) for x in args], check=True, capture_output=True,
                          stdin=subprocess.DEVNULL, env=env, timeout=timeout).stdout


def validate_local(args):
    if any(os.environ.get(name) for name in FORBIDDEN_ENV):
        raise ValueError("local pilot signing only; other signing environments forbidden")
    if any((ROOT / name).exists() or (ROOT / name).is_symlink()
           for name in ("release.properties", "keystore.properties")):
        raise ValueError("production signing configuration present")
    pins = (args.expected_signer_sha256, args.pilot_cert, args.production_cert, args.local_field_cert)
    if not all(re.fullmatch(r"[0-9a-f]{64}", pin) for pin in pins) or len(set(pins)) != len(pins):
        raise ValueError("independently enrolled distinct certificates required")
    key, out = args.keystore, args.output
    if (not key.is_absolute() or key.is_symlink() or not key.is_file()
            or key.resolve().is_relative_to(ROOT)):
        raise ValueError("use an existing external private pilot keystore")
    if (not out.is_absolute() or out.exists() or out.is_symlink()
            or out.resolve().is_relative_to(ROOT) or not out.parent.is_dir()):
        raise ValueError("use a new external output directory")
    if not re.fullmatch(r"[A-Za-z0-9_.-]{1,80}", args.alias):
        raise ValueError("invalid local pilot alias")
    if not args.android_sdk.is_absolute():
        raise ValueError("trusted SDK path must be absolute")


def check_pilot_identity(report):
    rows = [row for row in report.splitlines() if row.startswith("package:")]
    if len(rows) != 1 or not re.match(r"package: name='com\.altamam\.app\.cloudpilot'(?:\s|$)", rows[0]):
        raise ValueError("not the independent Cloud Pilot APK")
    for marker in ("uses-permission: name='android.permission.INTERNET'",
                   "uses-permission: name='android.permission.ACCESS_NETWORK_STATE'",
                   "launchable-activity: name='com.altamam.app.pilot.CloudPilotActivity'"):
        if marker not in report:
            raise ValueError("unexpected pilot manifest")
    if "launchable-activity: name='com.altamam.app.ui.LoginActivity'" in report:
        raise ValueError("local login must not be exposed")


def pilot_version_code(report):
    check_pilot_identity(report)
    row = next(row for row in report.splitlines() if row.startswith("package:"))
    values = re.findall(r"(?:^|\s)versionCode='([^']*)'(?=\s|$)", row)
    if len(values) != 1 or not re.fullmatch(r"[1-9][0-9]{0,9}", values[0]):
        raise ValueError("invalid pilot version code")
    version = int(values[0])
    if not 1 <= version <= 2100000000:
        raise ValueError("pilot version code out of range")
    return version


def require_upgrade(current_badging, previous_badging):
    if pilot_version_code(current_badging) <= pilot_version_code(previous_badging):
        raise ValueError("pilot upgrade requires a strictly newer version")


def verify_previous(args, folder, signer, aapt, current_badging):
    """Read-only comparison with an independently pinned prior signed APK."""
    if args.previous_apk is None:
        return
    previous = Path(folder) / "previous-pilot.apk"
    # Snapshot the exact pinned bytes before inspecting signature and manifest.
    with args.previous_apk.open("rb") as source, previous.open("xb") as output:
        count = 0
        while True:
            block = source.read(65536)
            if not block:
                break
            count += len(block)
            if count > MAX_APK:
                raise ValueError("previous APK too large")
            output.write(block)
    if not hmac.compare_digest(sha_apk(previous), args.previous_apk_sha256):
        raise ValueError("previous APK digest mismatch")
    cert = fingerprint(run([signer, "verify", "--print-certs", previous]).decode("utf-8"))
    if not hmac.compare_digest(cert, args.pilot_cert):
        raise ValueError("previous APK signer differs from enrolled pilot")
    previous_badging = run([aapt, "dump", "badging", previous]).decode("utf-8")
    require_upgrade(current_badging, previous_badging)


def sha_apk(path):
    with path.open("rb") as stream:
        return digest(stream, MAX_APK)[0]


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("archive", type=Path)
    parser.add_argument("--expected-source", required=True)
    parser.add_argument("--expected-archive-sha256", required=True)
    parser.add_argument("--expected-signer-sha256", required=True)
    parser.add_argument("--android-sdk", type=Path, required=True)
    parser.add_argument("--keystore", type=Path, required=True)
    parser.add_argument("--alias", required=True)
    parser.add_argument("--pilot-cert", required=True)
    parser.add_argument("--production-cert", required=True)
    parser.add_argument("--local-field-cert", required=True)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--previous-apk", type=Path, help="Independently verified prior signed pilot APK")
    parser.add_argument("--previous-apk-sha256", help="Independently retained SHA-256 of prior APK")
    args = parser.parse_args()
    try:
        validate_local(args)
        if (args.previous_apk is None) != (args.previous_apk_sha256 is None):
            raise ValueError("both previous APK arguments are required together")
        if args.previous_apk is not None:
            if not re.fullmatch(r"[0-9a-f]{64}", args.previous_apk_sha256):
                raise ValueError("invalid previous APK digest")
            if not args.previous_apk.is_file() or args.previous_apk.is_symlink():
                raise ValueError("previous APK must be a regular non-symlink file")
        evidence = check(args.archive, args.expected_source, args.expected_archive_sha256,
                         args.expected_signer_sha256, args.android_sdk)
        tools = args.android_sdk.resolve() / "build-tools" / "36.0.0"
        signer, aapt, align = (tools / name for name in ("apksigner", "aapt2", "zipalign"))
        if not all(path.is_file() and os.access(path, os.X_OK) for path in (signer, aapt, align)):
            raise ValueError("required trusted SDK tools missing")
        with tempfile.TemporaryDirectory(prefix="altamam-private-pilot-") as directory:
            original = Path(directory) / APK
            signed = Path(directory) / "Al-Tamam-Cloud-Pilot-local-signed.apk"
            # Re-read only the fixed, previously validated member. Compare the exact
            # bytes again before signing; reject any intervening archive change.
            with zipfile.ZipFile(args.archive) as bundle, bundle.open(APK) as source, original.open("xb") as output:
                count = 0
                while True:
                    block = source.read(65536)
                    if not block:
                        break
                    count += len(block)
                    if count > MAX_APK:
                        raise ValueError("APK too large")
                    output.write(block)
            if not hmac.compare_digest(sha_apk(original), evidence["apk_sha256"]):
                raise ValueError("download changed")
            badging = run([aapt, "dump", "badging", original]).decode("utf-8")
            pilot_version_code(badging)
            verify_previous(args, directory, signer, aapt, badging)
            run([align, "-c", "4", original])
            if not sys.stdin.isatty():
                raise ValueError("password prompts require a private interactive terminal")
            env = dict(os.environ)
            try:
                env[STORE_ENV] = getpass.getpass("Pilot keystore password: ")
                env[KEY_ENV] = getpass.getpass("Pilot signing key password: ")
                if not env[STORE_ENV] or not env[KEY_ENV]:
                    raise ValueError("empty signing password")
                certificate = run(["keytool", "-exportcert", "-keystore", args.keystore,
                                   "-alias", args.alias, "-storepass:env", STORE_ENV], env=env)
                if not certificate or not hmac.compare_digest(hashlib.sha256(certificate).hexdigest(), args.pilot_cert):
                    raise ValueError("keystore certificate does not match enrolled pilot")
                run([signer, "sign", "--ks", args.keystore, "--ks-key-alias", args.alias,
                     "--ks-pass", "env:" + STORE_ENV, "--key-pass", "env:" + KEY_ENV,
                     "--v4-signing-enabled", "false", "--out", signed, original], env=env)
            finally:
                env.pop(STORE_ENV, None)
                env.pop(KEY_ENV, None)
            actual = fingerprint(run([signer, "verify", "--print-certs", signed]).decode("utf-8"))
            if not hmac.compare_digest(actual, args.pilot_cert):
                raise ValueError("output signer mismatch")
            if run([aapt, "dump", "badging", signed]).decode("utf-8") != badging:
                raise ValueError("output package or version changed")
            run([align, "-c", "4", signed])
            record = {"schema": 1, "package": PACKAGE, "source_commit": args.expected_source,
                      "original_archive_sha256": args.expected_archive_sha256,
                      "original_apk_sha256": evidence["apk_sha256"],
                      "original_signer_sha256": args.expected_signer_sha256,
                      "signed_apk_sha256": sha_apk(signed), "pilot_signer_sha256": actual,
                      "scope": "private_local_pilot_only", "field_approved": False,
                      "physical_upgrade_verified": False}
            args.output.mkdir(mode=0o700)
            candidate = args.output / signed.name
            with signed.open("rb") as source, candidate.open("xb") as output:
                shutil.copyfileobj(source, output)
            if sha_apk(candidate) != record["signed_apk_sha256"]:
                raise ValueError("copied APK mismatch")
            with (args.output / "LOCAL_PILOT_SIGNING.json").open("x", encoding="utf-8") as output:
                json.dump(record, output, sort_keys=True, indent=2)
                output.write("\n")
    except (OSError, ValueError, RuntimeError, zipfile.BadZipFile, NotImplementedError,
            EOFError, subprocess.SubprocessError, KeyboardInterrupt):
        print("BLOCKED: local pilot signing; no approved APK", file=sys.stderr)
        return 1
    print("PASS: private pilot signature verified; installation and upgrade not approved")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
