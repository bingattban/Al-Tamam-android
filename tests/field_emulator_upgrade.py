"""Disposable emulator upgrade: prove repository baseline and approval keys survive APK replacement."""
import hashlib
import os
from pathlib import Path
import re
import subprocess
import time

from check_field_upgrade_preflight import inspect, compare, signer

PACKAGE = "com.altamam.app.acceptance"
RUNNER = PACKAGE + ".test/com.altamam.app.FoundationInstrumentation"
SERIAL = "emulator-5554"


def check_probe(output, phase):
    lines = output.splitlines()
    if ([line for line in lines if line.strip().startswith("PASS_RESTART:")] !=
            [f"PASS_RESTART: {phase}"] or
            [line.strip() for line in lines if line.strip().startswith("INSTRUMENTATION_CODE:")] !=
            ["INSTRUMENTATION_CODE: -1"] or
            re.search(r"FAIL:|INSTRUMENTATION_FAILED|INSTRUMENTATION_ABORTED", output)):
        raise ValueError("instrumentation did not prove phase " + phase)


def checked(*args, timeout=90):
    return subprocess.run(args, check=True, capture_output=True, text=True,
                          timeout=timeout).stdout


def adb(*args, timeout=90):
    return checked("adb", "-s", SERIAL, *args, timeout=timeout)


def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def require_emulator():
    if (adb("get-state").strip() != "device" or
            adb("shell", "getprop", "ro.kernel.qemu").strip() != "1" or
            adb("shell", "getprop", "sys.boot_completed").strip() != "1"):
        raise ValueError("fresh CI emulator required")


def version():
    rows = re.findall(r"^\s*versionCode=(\d+)(?:\s|$)", adb("shell", "dumpsys", "package", PACKAGE), re.M)
    if len(rows) != 1:
        raise ValueError("installed version ambiguous")
    return int(rows[0])


def uid():
    rows = [line for line in adb("shell", "pm", "list", "packages", "-U", PACKAGE).splitlines()
            if line.startswith("package:" + PACKAGE + " ")]
    if len(rows) != 1:
        raise ValueError("installed UID ambiguous")
    match = re.fullmatch(r"package:" + re.escape(PACKAGE) + r" uid:(\d+)", rows[0].strip())
    if not match:
        raise ValueError("invalid installed UID")
    return match.group(1)


def install(apk, replace=False):
    result = adb("install", *(["-r"] if replace else []), str(apk), timeout=120)
    if result.splitlines().count("Success") != 1:
        raise ValueError("installation not confirmed")


def upgrade(old, old_test, new, new_test, tools, pin, old_hash, new_hash, scratch):
    require_emulator()
    if adb("shell", "pm", "list", "packages", PACKAGE).strip():
        raise ValueError("acceptance package already present")
    if (digest(old) != old_hash or digest(new) != new_hash or
            compare(inspect(old, tools), inspect(new, tools), pin) != (2, 3)):
        raise ValueError("wrong upgrade APK inputs")
    for test in (old_test, new_test):
        if signer(checked(str(tools / "apksigner"), "verify", "--verbose",
                          "--print-certs", str(test))) != pin:
            raise ValueError("test signer mismatch")
        rows = [line for line in checked(str(tools / "aapt"), "dump", "badging",
                                        str(test)).splitlines() if line.startswith("package:")]
        if len(rows) != 1 or not re.match(r"package: name='com\.altamam\.app\.acceptance\.test'(?:\s|$)", rows[0]):
            raise ValueError("test package mismatch")
    for apk, mode in ((old, "local-apk"), (new, "local-apk"),
                      (old_test, "local-test-apk"), (new_test, "local-test-apk")):
        report = scratch / (apk.name + ".permissions")
        report.write_text(checked(str(tools / "aapt"), "dump", "permissions", str(apk)))
        checked("python3", "tests/check_build_integrity.py", mode, str(report))
    install(old)
    install(old_test)
    if version() != 2:
        raise ValueError("old APK version not installed")
    original_uid = uid()
    check_probe(adb("shell", "am", "instrument", "-w", "-r",
                    "-e", "acceptance_restart_phase", "prepare", RUNNER), "prepare")
    adb("shell", "am", "force-stop", PACKAGE)
    # Replace in place; do not uninstall or clear application data.
    install(new, replace=True)
    install(new_test, replace=True)
    if version() != 3 or uid() != original_uid:
        raise ValueError("upgrade version or UID mismatch")
    check_probe(adb("shell", "am", "instrument", "-w", "-r",
                    "-e", "acceptance_restart_phase", "verify", RUNNER), "verify")
    print("PASS: real APK replacement 2 -> 3 preserved UID, encrypted baseline and approval keys")


def run_on_fresh_emulator(old, old_test, new, new_test, tools, pin, old_hash, new_hash, scratch):
    if not Path("/dev/kvm").exists():
        raise ValueError("KVM required")
    if checked("adb", "devices").splitlines()[1:] and any(
            line.strip() for line in checked("adb", "devices").splitlines()[1:]):
        raise ValueError("unexpected existing device")
    env = dict(os.environ, ANDROID_AVD_HOME=str(scratch / "avd"))
    Path(env["ANDROID_AVD_HOME"]).mkdir()
    subprocess.run(["avdmanager", "create", "avd", "-n", "altamam-field-upgrade",
                    "-k", "system-images;android-35;google_apis;x86_64"],
                   input="no\n", text=True, env=env, check=True, capture_output=True, timeout=120)
    with (scratch / "emulator.log").open("wb") as log:
        process = subprocess.Popen(["emulator", "-avd", "altamam-field-upgrade", "-no-window",
                                    "-no-audio", "-no-snapshot", "-no-boot-anim",
                                    "-gpu", "swiftshader_indirect", "-accel", "on", "-port", "5554"],
                                   env=env, stdout=log, stderr=subprocess.STDOUT)
        try:
            adb("wait-for-device", timeout=180)
            deadline = time.monotonic() + 300
            while time.monotonic() < deadline:
                if process.poll() is not None:
                    raise ValueError("emulator exited")
                if adb("shell", "getprop", "sys.boot_completed", timeout=15).strip() == "1":
                    break
                time.sleep(3)
            else:
                raise ValueError("emulator boot timed out")
            upgrade(old, old_test, new, new_test, tools, pin, old_hash, new_hash, scratch)
        finally:
            if process.poll() is None:
                process.terminate()
                try:
                    process.wait(timeout=20)
                except subprocess.TimeoutExpired:
                    process.kill()
                    process.wait(timeout=20)
