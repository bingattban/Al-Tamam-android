"""Accept an exact locally signed pair on a fresh disposable emulator, not on a phone."""
import argparse
from contextlib import contextmanager
import fcntl
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import time
import stat
import tempfile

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


# Local operator must independently trust the SDK, OS, emulator image and ADB server.
# Pins additionally catch substituted entry points and apksigner's executable JAR.
SDK_FILES = ("platform-tools/adb", "build-tools/36.0.0/aapt",
             "build-tools/36.0.0/apksigner", "build-tools/36.0.0/lib/apksigner.jar")
MIN_WINDOW_SECONDS = 1500


def read_policy(path, expected_sha):
    if not re.fullmatch(r"[0-9a-f]{64}", expected_sha) or path.is_symlink():
        raise ValueError("independently reviewed policy required")
    with path.open("rb") as stream:
        raw = stream.read(32769)
    import hashlib
    if len(raw) > 32768 or hashlib.sha256(raw).hexdigest() != expected_sha:
        raise ValueError("policy digest mismatch")
    from check_field_delivery_upgrade import unique_object
    policy = json.loads(raw, object_pairs_hook=unique_object)
    if not isinstance(policy, dict) or set(policy) != {"sdk_sha256", "app_permissions", "test_permissions"}:
        raise ValueError("invalid policy")
    pins = policy["sdk_sha256"]
    if not isinstance(pins, dict) or set(pins) != set(SDK_FILES) or not all(
            isinstance(v, str) and re.fullmatch(r"[0-9a-f]{64}", v) for v in pins.values()):
        raise ValueError("invalid SDK pins")
    for key in ("app_permissions", "test_permissions"):
        entries = policy[key]
        if not isinstance(entries, list) or not all(isinstance(v, str) and re.fullmatch(
                r"[A-Za-z0-9_.]+", v) for v in entries) or len(set(entries)) != len(entries):
            raise ValueError("invalid reviewed permission set")
    return policy


def verify_sdk(sdk, pins):
    if not sdk.is_absolute() or sdk.is_symlink():
        raise ValueError("trusted absolute SDK required")
    for name in SDK_FILES:
        path = sdk / name
        if path.resolve() != path or not path.is_file() or digest(path) != pins[name]:
            raise ValueError("SDK file does not match independent review")


def permission_set(report):
    result = set()
    for line in report.splitlines():
        if line.strip().startswith("uses-permission"):
            match = re.fullmatch(r"uses-permission(?:-sdk-\d+)?: name='([^']+)'(?:\s+.*)?", line.strip())
            if not match:
                raise ValueError("malformed permission report")
            result.add(match.group(1))
    return result


@contextmanager
def serial_lock(serial):
    # Per-user local ADB namespace; not a defence against hostile same-user code.
    root = Path("/tmp") / f"altamam-field-locks-{os.getuid()}"
    root.mkdir(mode=0o700, exist_ok=True)
    st = root.lstat()
    if not stat.S_ISDIR(st.st_mode) or st.st_uid != os.getuid() or st.st_mode & 0o077:
        raise ValueError("unsafe emulator lock directory")
    fd = os.open(root / serial, os.O_CREAT | os.O_RDWR | os.O_NOFOLLOW, 0o600)
    try:
        st = os.fstat(fd)
        if not stat.S_ISREG(st.st_mode) or st.st_uid != os.getuid() or st.st_mode & 0o077:
            raise ValueError("unsafe emulator lock")
        fcntl.flock(fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
        yield
    finally:
        os.close(fd)


def verify_installed(adb, hashes, scratch):
    for package, expected in zip((PACKAGE, PACKAGE + ".test"), hashes):
        paths = adb("shell", "pm", "path", package).splitlines()
        if len(paths) != 1 or not re.fullmatch(r"package:/data/app/[A-Za-z0-9_./+=~-]+/base\.apk", paths[0]):
            raise ValueError("unexpected installed APK path")
        with tempfile.TemporaryDirectory(dir=scratch) as tmp:
            local = Path(tmp) / "installed.apk"
            adb("pull", paths[0].removeprefix("package:"), str(local), timeout=90)
            if not local.is_file() or digest(local) != expected:
                raise ValueError("installed APK differs from reviewed bytes")


def verify_pair(directory, tools, version, pin, hashes, policy):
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
        report = run(str(tools / "aapt"), "dump", "permissions", str(path))
        if (not local_apk_permissions(report, test_apk=is_test)
                or permission_set(report) != set(policy["test_permissions" if is_test else "app_permissions"])):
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


def accept_pair(directory, sdk, serial, source, version, pin, hashes, output, policy, policy_sha):
    require_local(os.environ)
    verify_source(source)
    if (not re.fullmatch(r"emulator-[0-9]+", serial) or not sdk.is_absolute()
            or not output.is_absolute() or output.exists() or output.is_symlink()
            or output.resolve().is_relative_to(ROOT.resolve())
            or output.resolve().is_relative_to(directory.resolve())):
        raise ValueError("fresh isolated emulator and external evidence directory required")
    verify_sdk(sdk, policy["sdk_sha256"])
    with serial_lock(serial):
        return accept_locked(directory, sdk, serial, source, version, pin, hashes, output, policy, policy_sha)


def accept_locked(directory, sdk, serial, source, version, pin, hashes, output, policy, policy_sha):
    tools = sdk / "build-tools/36.0.0"
    adb_path = str(sdk / "platform-tools/adb")

    def adb(*args, timeout=90):
        return run(adb_path, "-s", serial, *args, timeout=timeout)

    def fresh():
        if (adb("get-state").strip() != "device" or
                adb("shell", "getprop", "ro.kernel.qemu").strip() != "1" or
                adb("shell", "getprop", "sys.boot_completed").strip() != "1"):
            raise ValueError("not a booted emulator")
        packages = adb("shell", "pm", "list", "packages", "-u").splitlines()
        if any(p.strip() in ("package:com.altamam.app", "package:" + PACKAGE,
                             "package:" + PACKAGE + ".test") for p in packages):
            raise ValueError("existing installation: use a fresh emulator")

    def epoch():
        raw = adb("shell", "date", "+%s").strip()
        if not re.fullmatch(r"[0-9]{10}", raw) or abs(int(raw) - time.time()) > 30:
            raise ValueError("invalid emulator clock")
        return int(raw)

    fresh()
    app, test = verify_pair(directory, tools, version, pin, hashes, policy)
    verify_manifest(directory, source, version, pin, hashes)
    output.mkdir(mode=0o700)
    for item in (app, test):
        shutil.copyfile(item, output / item.name)
    shutil.copyfile(file_at(directory, "LOCAL_SIGNED_PAIR.json"), output / "LOCAL_SIGNED_PAIR.json")
    verify_manifest(output, source, version, pin, hashes)
    app, test = verify_pair(output, tools, version, pin, hashes, policy)
    fresh()
    start = epoch()
    # Full suite and the two existing restart phases must fit within one Yemen day.
    if seconds_until_midnight(start) < MIN_WINDOW_SECONDS:
        raise ValueError("insufficient stable Yemen date window; retry on fresh emulator")
    for apk, expected_hash in zip((app, test), hashes):
        if digest(apk) != expected_hash:
            raise ValueError("APK changed before install")
        if adb("install", str(apk), timeout=120).splitlines().count("Success") != 1:
            raise ValueError("installation not confirmed")
    verify_installed(adb, hashes, output)
    log = adb("shell", "am", "instrument", "-w", "-r", RUNNER, timeout=600)
    (output / "instrumentation.log").write_text(log, encoding="utf-8")
    if not accepted(log) or validate(log) != 16:
        raise ValueError("incomplete device acceptance")
    env = dict(os.environ, PATH=str(sdk / "platform-tools") + os.pathsep + os.environ["PATH"])
    run("bash", "tests/run_android_restart_probe.sh", serial, str(output), env=env, timeout=240)
    verify_installed(adb, hashes, output)
    verify_sdk(sdk, policy["sdk_sha256"])
    if official_day(epoch()) != official_day(start):
        raise ValueError("Yemen date changed")
    verify_pair(output, tools, version, pin, hashes, policy)
    verify_manifest(output, source, version, pin, hashes)
    verify_source(source)
    record = {"schema": 1, "source_commit": source, "version_code": version,
              "certificate_sha256": pin, "app_sha256": hashes[0], "test_sha256": hashes[1],
              "instrumentation_groups": 16, "restart_probe": "passed",
              "reviewed_policy_sha256": policy_sha,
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
    parser.add_argument("--reviewed-policy", type=Path, required=True)
    parser.add_argument("--policy-sha256", required=True)
    args = parser.parse_args()
    try:
        policy = read_policy(args.reviewed_policy, args.policy_sha256)
        accept_pair(args.directory, args.sdk, args.serial, args.source, args.version,
                    args.trusted_cert.lower(), args.expected_hashes, args.output, policy, args.policy_sha256)
    except (OSError, ValueError, KeyError, TypeError, subprocess.SubprocessError):
        print("BLOCKED: local signed device acceptance; no field release approved. "
              "Keep partial evidence; retry with a new evidence directory and fresh emulator.", file=sys.stderr)
        return 1
    print("PASS: exact local signed pair passed full device and restart acceptance; not field release approval")
    return 0


if __name__ == "__main__":
    sys.exit(main())
