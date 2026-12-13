"""Build a locally signed field rehearsal pair, never a published/accepted APK."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile

from check_field_upgrade_preflight import inspect, signer
from field_apk_delivery_identity import digest

ROOT = Path(__file__).resolve().parents[1]
FIELD_NAMES = ("ALTAMAM_FIELD_KEYSTORE_FILE", "ALTAMAM_FIELD_STORE_PASSWORD",
               "ALTAMAM_FIELD_KEY_ALIAS", "ALTAMAM_FIELD_KEY_PASSWORD")
PRODUCTION_NAMES = ("KEYSTORE_FILE", "KEYSTORE_PASSWORD", "KEY_ALIAS", "KEY_PASSWORD",
                    "KEYSTORE_BASE64", "ALTAMAM_SIGNED_RELEASE")


def validate_key(root, env, field_pin, production_pin):
    if not all(re.fullmatch(r"[0-9a-fA-F]{64}", pin) for pin in (field_pin, production_pin)):
        raise ValueError("invalid independently enrolled certificate fingerprint")
    if field_pin.lower() == production_pin.lower():
        raise ValueError("field and production certificate must differ")
    if any(env.get(name) for name in PRODUCTION_NAMES):
        raise ValueError("production signing environment is forbidden")
    if not all(env.get(name) for name in FIELD_NAMES):
        raise ValueError("missing field signing credentials")
    if any((root / name).exists() or (root / name).is_symlink()
           for name in ("release.properties", "keystore.properties")):
        raise ValueError("local production signing configuration is forbidden")
    path = Path(env[FIELD_NAMES[0]])
    if (not path.is_absolute() or path.is_symlink() or not path.is_file()
            or path.resolve().is_relative_to(root.resolve())):
        raise ValueError("field keystore must be external")
    public = subprocess.run(
        ["keytool", "-exportcert", "-keystore", str(path), "-alias", env[FIELD_NAMES[2]],
         "-storepass:env", FIELD_NAMES[1]], env=env, check=True, capture_output=True,
        timeout=30).stdout
    if not public or hashlib.sha256(public).hexdigest() != field_pin.lower():
        raise ValueError("keystore does not match independent field certificate")
    return field_pin.lower()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--source", required=True)
    parser.add_argument("--version", required=True)
    parser.add_argument("--field-cert", required=True)
    parser.add_argument("--production-cert", required=True)
    parser.add_argument("--build-tools", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    try:
        env = dict(os.environ)
        if env.get("GITHUB_ACTIONS") or env.get("CI"):
            raise ValueError("only a trusted local rehearsal workspace is permitted")
        if (not re.fullmatch(r"[0-9a-f]{40}", args.source)
                or not re.fullmatch(r"[1-9][0-9]{0,9}", args.version)
                or not 2 <= int(args.version) <= 2100000000):
            raise ValueError("invalid source or version")
        out = args.output
        if (not args.build_tools.is_absolute() or not out.is_absolute()
                or out.resolve().is_relative_to(ROOT.resolve())
                or out.exists() or out.is_symlink()):
            raise ValueError("use a new external output directory")
        head = subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=ROOT, text=True).strip()
        dirty = subprocess.check_output(["git", "status", "--porcelain", "--untracked-files=all"],
                                        cwd=ROOT, text=True)
        if head != args.source or dirty:
            raise ValueError("source must match reviewed clean checkout")
        pin = validate_key(ROOT, env, args.field_cert, args.production_cert)
        # Isolate checkout and outputs from concurrent edits in the caller's tree.
        # Trusted local OS/user and Git object store are still required.
        with tempfile.TemporaryDirectory(prefix="altamam-local-source-") as tmp:
            build_root = Path(tmp) / "source"
            subprocess.run(["git", "worktree", "add", "--detach", str(build_root), args.source],
                           cwd=ROOT, check=True, capture_output=True)
            try:
                if subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=build_root, text=True).strip() != args.source:
                    raise ValueError("isolated source mismatch")
                if subprocess.check_output(["git", "status", "--porcelain", "--untracked-files=all"],
                                           cwd=build_root, text=True):
                    raise ValueError("isolated source unclean")
                env["ALTAMAM_FIELD_SIGNING"] = "true"
                for folder in ("app/build/outputs/apk/debug", "app/build/outputs/apk/androidTest/debug"):
                    path = build_root / folder
                    if path.exists() or path.is_symlink():
                        raise ValueError("stale APK output; use a fresh workspace")
                subprocess.run(["python3", "tests/check_build_integrity.py", "wrapper"],
                               cwd=build_root, check=True, capture_output=True)
                subprocess.run(["bash", "./gradlew", "--no-daemon", "--no-build-cache",
                                "--no-configuration-cache", "--console=plain",
                                "-PacceptanceSandbox=true", "-PsqlcipherProbe=false",
                                "-PcloudPilot=false", "-PfieldPreviewVersion=" + args.version,
                                ":app:assembleDebug", ":app:assembleDebugAndroidTest"],
                               cwd=build_root, env=env, check=True, stdout=subprocess.DEVNULL,
                               stderr=subprocess.DEVNULL, timeout=1800)
                for name in (*FIELD_NAMES, "ALTAMAM_FIELD_SIGNING"):
                    env.pop(name, None)
                app = build_root / "app/build/outputs/apk/debug/app-debug.apk"
                test = build_root / "app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk"
                version, actual = inspect(app, args.build_tools)
                if version != int(args.version) or actual != pin:
                    raise ValueError("unexpected application version or signer")
                if not test.is_file() or test.is_symlink():
                    raise ValueError("missing instrumentation APK")
                report = subprocess.check_output([str(args.build_tools / "apksigner"), "verify",
                                                  "--verbose", "--print-certs", str(test)], text=True,
                                                 timeout=60)
                if signer(report) != pin:
                    raise ValueError("instrumentation APK signer mismatch")
                badging = subprocess.check_output([str(args.build_tools / "aapt"), "dump", "badging",
                                                    str(test)], text=True, timeout=60)
                rows = [line for line in badging.splitlines() if line.startswith("package:")]
                if len(rows) != 1 or not re.match(r"package: name='com\.altamam\.app\.acceptance\.test'(?:\s|$)", rows[0]):
                    raise ValueError("instrumentation APK identity mismatch")
                if subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=build_root, text=True).strip() != args.source:
                    raise ValueError("source changed during build")
                if subprocess.check_output(["git", "status", "--porcelain", "--untracked-files=all"],
                                           cwd=build_root, text=True):
                    raise ValueError("source changed during build")
                out.mkdir(mode=0o700)
                shutil.copyfile(app, out / "app.apk")
                shutil.copyfile(test, out / "test.apk")
                record = {"schema": 1, "source_commit": args.source, "version_code": version,
                          "certificate_sha256": pin, "app_sha256": digest(app), "test_sha256": digest(test),
                          "scope": "local_signed_unaccepted"}
                if digest(out / "app.apk") != record["app_sha256"] or digest(out / "test.apk") != record["test_sha256"]:
                    raise ValueError("copied pair mismatch")
                with (out / "LOCAL_SIGNED_PAIR.json").open("x", encoding="utf-8") as stream:
                    json.dump(record, stream, sort_keys=True, indent=2)
                    stream.write("\n")
                (out / "NOT_ACCEPTED.txt").write_text(
                    "Local signed rehearsal only; no device acceptance, CI publication or upgrade approval.\n")
            finally:
                subprocess.run(["git", "worktree", "remove", "--force", str(build_root)],
                               cwd=ROOT, check=True, capture_output=True)
    except (OSError, ValueError, subprocess.SubprocessError):
        print("BLOCKED: field signing rehearsal; no accepted APK", file=sys.stderr)
        return 1
    print("PASS: separately signed rehearsal pair; full device acceptance still required")
    return 0


if __name__ == "__main__":
    sys.exit(main())
