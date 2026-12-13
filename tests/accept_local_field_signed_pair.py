"""Accept an exact locally signed pair on a fresh disposable emulator, not on a phone."""
import argparse
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import time

from build_local_field_signed_pair import FIELD_NAMES, PRODUCTION_NAMES
from check_build_integrity import local_apk_permissions
from check_field_upgrade_preflight import inspect, signer
from check_instrumentation_result import accepted
from field_apk_delivery_identity import digest, file_at
from verify_device_completion import validate
from ci_device_date_guard import official_day, seconds_until_midnight

ROOT = Path(__file__).resolve().parents[1]
PACKAGE = "com.altamam.app.acceptance"
RUNNER = PACKAGE + ".test/com.altamam.app.FoundationInstrumentation"


def run(*args, timeout=90, env=None):
    return subprocess.run(args, cwd=ROOT, check=True, capture_output=True,
                          text=True, timeout=timeout, env=env).stdout


def require_local(env):
    if any(env.get(name) for name in ("CI", "GITHUB_ACTIONS", "ALTAMAM_FIELD_SIGNING",
                                      "ALTAMAM_FIELD_FIXTURE", *FIELD_NAMES, *PRODUCTION_NAMES)):
        raise ValueError("local acceptance requires a separate secret-free session")
    if any((ROOT / name).exists() or (ROOT / name).is_symlink()
           for name in ("release.properties", "keystore.properties")):
        raise ValueError("production signing configuration forbidden")


def verify_pair(directory, tools, version, pin, hashes):
    if (not directory.is_dir() or directory.is_symlink() or not tools.is_absolute()
            or not re.fullmatch(r"[0-9a-f]{64}", pin)
            or len(hashes) != 2 or any(not re.fullmatch(r"[0-9a-f]{64}", h) for h in hashes)):
        raise ValueError("invalid reviewed pair identity")
    app, test = (file_at(directory, name) for name in ("app.apk", "test.apk"))
    if [digest(app), digest(test)] != list(hashes):
        raise ValueError("pair digest mismatch")
    if inspect(app, tools) != (version, pin):
        raise ValueError("application signer/version mismatch")
    if signer(run(str(tools / "apksigner"), "verify", "--verbose", "--print-certs", str(test))) != pin:
        raise ValueError("instrumentation certificate mismatch")
    rows = [line for line in run(str(tools / "aapt"), "dump", "badging", str(test)).splitlines()
            if line.startswith("package:")]
    if len(rows) != 1 or not re.match(r"package: name='com\.altamam\.app\.acceptance\.test'(?:\s|$)", rows[0]):
        raise ValueError("instrumentation identity mismatch")
    for path, is_test in ((app, False), (test, True)):
        if not local_apk_permissions(run(str(tools / "aapt"), "dump", "permissions", str(path)), test_apk=is_test):
            raise ValueError("network or package isolation failed")
    if [digest(app), digest(test)] != list(hashes):
        raise ValueError("APK changed during verification")
    return app, test


def verify_manifest(directory, source, version, pin, hashes):
    if not 2 <= version <= 2100000000:
        raise ValueError("invalid field version")
    path = file_at(directory, "LOCAL_SIGNED_PAIR.json")
    with path.open("rb") as stream:
        raw = stream.read(8193)
    if len(raw) > 8192:
        raise ValueError("oversized pair manifest")
    expected = {"schema": 1, "source_commit": source, "version_code": version,
                "certificate_sha256": pin, "app_sha256": hashes[0], "test_sha256": hashes[1],
                "scope": "local_signed_unaccepted"}
    # Match the exact canonical producer format (also excludes duplicate keys).
    if raw != (json.dumps(expected, sort_keys=True, indent=2) + "\n").encode("utf-8"):
        raise ValueError("pair source/identity manifest mismatch")


def verify_source(source):
    if (not re.fullmatch(r"[0-9a-f]{40}", source)
            or run("git", "rev-parse", "HEAD").strip() != source
            or run("git", "status", "--porcelain", "--untracked-files=all").strip()):
        raise ValueError("reviewed clean source required")


def accept_pair(directory, sdk, serial, source, version, pin, hashes, output):
    require_local(os.environ)
    verify_source(source)
    if (not re.fullmatch(r"emulator-[0-9]+", serial) or not sdk.is_absolute()
            or not output.is_absolute() or output.exists() or output.is_symlink()
            or output.resolve().is_relative_to(ROOT.resolve())
            or output.resolve().is_relative_to(directory.resolve())):
        raise ValueError("fresh isolated emulator and external evidence directory required")
    tools = sdk / "build-tools/36.0.0"
    adb_path = str(sdk / "platform-tools/adb")

    def adb(*args, timeout=90):
        return run(adb_path, "-s", serial, *args, timeout=timeout)

    def fresh():
        if (adb("get-state").strip() != "device" or
                adb("shell", "getprop", "ro.kernel.qemu").strip() != "1" or
                adb("shell", "getprop", "sys.boot_completed").strip() != "1"):
            raise ValueError("not a booted emulator")
        packages = adb("shell", "pm", "list", "packages").splitlines()
        if any(p.strip() in ("package:com.altamam.app", "package:" + PACKAGE,
                             "package:" + PACKAGE + ".test") for p in packages):
            raise ValueError("existing installation: use a fresh emulator")

    def epoch():
        raw = adb("shell", "date", "+%s").strip()
        if not re.fullmatch(r"[0-9]{10}", raw) or abs(int(raw) - time.time()) > 30:
            raise ValueError("invalid emulator clock")
        return int(raw)

    fresh()
    app, test = verify_pair(directory, tools, version, pin, hashes)
    verify_manifest(directory, source, version, pin, hashes)
    output.mkdir(mode=0o700)
    for item in (app, test):
        shutil.copyfile(item, output / item.name)
    shutil.copyfile(file_at(directory, "LOCAL_SIGNED_PAIR.json"), output / "LOCAL_SIGNED_PAIR.json")
    verify_manifest(output, source, version, pin, hashes)
    app, test = verify_pair(output, tools, version, pin, hashes)
    fresh()
    start = epoch()
    # Full suite and the two existing restart phases must fit within one Yemen day.
    if seconds_until_midnight(start) < 840:
        raise ValueError("insufficient stable Yemen date window; retry on fresh emulator")
    for apk, expected_hash in zip((app, test), hashes):
        if digest(apk) != expected_hash:
            raise ValueError("APK changed before install")
        if adb("install", str(apk), timeout=120).splitlines().count("Success") != 1:
            raise ValueError("installation not confirmed")
    log = adb("shell", "am", "instrument", "-w", "-r", RUNNER, timeout=600)
    (output / "instrumentation.log").write_text(log, encoding="utf-8")
    if not accepted(log) or validate(log) != 16:
        raise ValueError("incomplete device acceptance")
    env = dict(os.environ, PATH=str(sdk / "platform-tools") + os.pathsep + os.environ["PATH"])
    run("bash", "tests/run_android_restart_probe.sh", serial, str(output), env=env, timeout=240)
    if official_day(epoch()) != official_day(start):
        raise ValueError("Yemen date changed")
    verify_pair(output, tools, version, pin, hashes)
    verify_manifest(output, source, version, pin, hashes)
    verify_source(source)
    record = {"schema": 1, "source_commit": source, "version_code": version,
              "certificate_sha256": pin, "app_sha256": hashes[0], "test_sha256": hashes[1],
              "instrumentation_groups": 16, "restart_probe": "passed",
              "scope": "local_disposable_emulator_only",
              "field_upgrade": "not_tested", "field_release": "not_approved"}
    with (output / "LOCAL_SIGNED_ACCEPTANCE.json").open("x", encoding="utf-8") as stream:
        json.dump(record, stream, sort_keys=True, indent=2)
        stream.write("\n")
    return record


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("directory", type=Path)
    parser.add_argument("--sdk", type=Path, required=True)
    parser.add_argument("--serial", required=True)
    parser.add_argument("--source", required=True)
    parser.add_argument("--version", type=int, required=True)
    parser.add_argument("--trusted-cert", required=True)
    parser.add_argument("--expected-hashes", nargs=2, required=True, metavar=("APP", "TEST"))
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    try:
        accept_pair(args.directory, args.sdk, args.serial, args.source, args.version,
                    args.trusted_cert.lower(), args.expected_hashes, args.output)
    except (OSError, ValueError, subprocess.SubprocessError):
        print("BLOCKED: local signed device acceptance; no field release approved", file=sys.stderr)
        return 1
    print("PASS: exact local signed pair passed full device and restart acceptance; not field release approval")
    return 0


if __name__ == "__main__":
    sys.exit(main())
