"""Rehearse an exact, separately accepted local signed upgrade on a disposable emulator."""
import argparse
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import time

from accept_local_field_signed_pair import (
    PACKAGE, ROOT, RUNNER, require_local, run, serial_lock, verify_installed,
    verify_manifest, verify_pair, verify_sdk, verify_source, read_policy,
)
from check_field_upgrade_preflight import compare
from check_instrumentation_result import accepted
from field_apk_delivery_identity import digest, file_at
from field_emulator_upgrade import check_probe
from verify_device_completion import validate
from ci_device_date_guard import official_day, seconds_until_midnight

MIN_UPGRADE_WINDOW = 2400


def verify_evidence(directory, tools, identity, pin, policy, policy_sha):
    source, version, app_hash, test_hash = identity
    hashes = [app_hash, test_hash]
    verify_manifest(directory, source, version, pin, hashes)
    pair = verify_pair(directory, tools, version, pin, hashes, policy)
    expected = {"schema": 1, "source_commit": source, "version_code": version,
                "certificate_sha256": pin, "app_sha256": app_hash, "test_sha256": test_hash,
                "instrumentation_groups": 16, "restart_probe": "passed",
                "reviewed_policy_sha256": policy_sha,
                "scope": "local_disposable_emulator_only",
                "field_upgrade": "not_tested", "field_release": "not_approved"}
    with file_at(directory, "LOCAL_SIGNED_ACCEPTANCE.json").open("rb") as stream:
        raw = stream.read(8193)
    if raw != (json.dumps(expected, sort_keys=True, indent=2) + "\n").encode("utf-8"):
        raise ValueError("local acceptance identity mismatch")
    log = file_at(directory, "instrumentation.log").read_text(encoding="utf-8")
    if not accepted(log) or validate(log) != 16:
        raise ValueError("incomplete original device evidence")
    for phase in ("prepare", "verify"):
        check_probe(file_at(directory, f"restart-{phase}.log").read_text(encoding="utf-8"), phase)
    return pair


def check_sources(previous, candidate):
    for source in (previous, candidate):
        if not re.fullmatch(r"[0-9a-f]{40}", source):
            raise ValueError("invalid reviewed source")
    if previous == candidate:
        raise ValueError("different source commits required")
    verify_source(candidate)
    run("git", "merge-base", "--is-ancestor", previous, candidate)


def installed_identity(adb):
    report = adb("shell", "dumpsys", "package", PACKAGE)
    versions = re.findall(r"^\s*versionCode=(\d+)(?:\s|$)", report, re.M)
    rows = [line for line in adb("shell", "pm", "list", "packages", "-U", PACKAGE).splitlines()
            if line.startswith("package:" + PACKAGE + " ")]
    if len(versions) != 1 or len(rows) != 1:
        raise ValueError("ambiguous installed identity")
    match = re.fullmatch(r"package:" + re.escape(PACKAGE) + r" uid:(\d+)", rows[0].strip())
    if not match:
        raise ValueError("invalid installed UID")
    return int(versions[0]), match.group(1)


def rehearse(adb, old_pair, new_pair, previous, candidate, output):
    old_version, new_version = previous[1], candidate[1]
    old_hashes, new_hashes = list(previous[2:]), list(candidate[2:])
    def install(pair, hashes, replacement):
        for apk, expected in zip(pair, hashes):
            if digest(apk) != expected:
                raise ValueError("APK bytes changed before installation")
            flags = ("-r",) if replacement else ()
            if adb("install", *flags, str(apk), timeout=120).splitlines().count("Success") != 1:
                raise ValueError("installation not confirmed")
        verify_installed(adb, hashes, output)

    def probe(phase):
        log = adb("shell", "am", "instrument", "-w", "-r",
                  "-e", "acceptance_restart_phase", phase, RUNNER, timeout=120)
        (output / f"upgrade-{phase}.log").write_text(log, encoding="utf-8")
        check_probe(log, phase)

    install(old_pair, old_hashes, False)
    version, uid = installed_identity(adb)
    if version != old_version:
        raise ValueError("previous APK not installed")
    probe("prepare")
    adb("shell", "am", "force-stop", PACKAGE)
    install(new_pair, new_hashes, True)
    if installed_identity(adb) != (new_version, uid):
        raise ValueError("upgrade version or UID changed")
    probe("verify")
    verify_installed(adb, new_hashes, output)
    if installed_identity(adb) != (new_version, uid):
        raise ValueError("candidate identity changed after verification")


def accept_upgrade(old, new, sdk, serial, previous, candidate, pin, policy, policy_sha, output):
    require_local(os.environ)
    check_sources(previous[0], candidate[0])
    compare((previous[1], pin), (candidate[1], pin), pin)
    if (not re.fullmatch(r"emulator-[0-9]+", serial) or not sdk.is_absolute()
            or not output.is_absolute() or output.exists() or output.is_symlink()
            or any(output.resolve().is_relative_to(p.resolve()) for p in (ROOT, old, new))
            or old.resolve() == new.resolve()):
        raise ValueError("distinct reviewed pairs and new external evidence directory required")
    verify_sdk(sdk, policy["sdk_sha256"])
    tools = sdk / "build-tools/36.0.0"

    def adb(*args, timeout=90):
        return run(str(sdk / "platform-tools/adb"), "-s", serial, *args, timeout=timeout)

    def fresh():
        if (adb("get-state").strip() != "device" or
                adb("shell", "getprop", "ro.kernel.qemu").strip() != "1" or
                adb("shell", "getprop", "sys.boot_completed").strip() != "1"):
            raise ValueError("booted disposable emulator required")
        if any(p.strip() in ("package:com.altamam.app", "package:" + PACKAGE,
                             "package:" + PACKAGE + ".test")
               for p in adb("shell", "pm", "list", "packages", "-u").splitlines()):
            raise ValueError("existing or retained installation")

    def epoch():
        raw = adb("shell", "date", "+%s").strip()
        if not re.fullmatch(r"[0-9]{10}", raw) or abs(int(raw) - time.time()) > 30:
            raise ValueError("invalid emulator clock")
        return int(raw)

    with serial_lock(serial):
        fresh()
        verify_evidence(old, tools, previous, pin, policy, policy_sha)
        verify_evidence(new, tools, candidate, pin, policy, policy_sha)
        output.mkdir(mode=0o700)
        copied = []
        for label, directory, identity in (("previous", old, previous), ("candidate", new, candidate)):
            target = output / label
            target.mkdir(mode=0o700)
            for name in ("app.apk", "test.apk", "LOCAL_SIGNED_PAIR.json",
                         "LOCAL_SIGNED_ACCEPTANCE.json", "instrumentation.log",
                         "restart-prepare.log", "restart-verify.log"):
                shutil.copyfile(file_at(directory, name), target / name)
            copied.append(verify_evidence(target, tools, identity, pin, policy, policy_sha))
        fresh()
        start = epoch()
        if seconds_until_midnight(start) < MIN_UPGRADE_WINDOW:
            raise ValueError("insufficient stable Yemen date window")
        rehearse(adb, copied[0], copied[1], previous, candidate, output)
        verify_sdk(sdk, policy["sdk_sha256"])
        if official_day(epoch()) != official_day(start):
            raise ValueError("Yemen date changed")
        verify_evidence(output / "previous", tools, previous, pin, policy, policy_sha)
        verify_evidence(output / "candidate", tools, candidate, pin, policy, policy_sha)
        check_sources(previous[0], candidate[0])
        record = {"schema": 1, "previous": list(previous), "candidate": list(candidate),
                  "certificate_sha256": pin, "reviewed_policy_sha256": policy_sha,
                  "scope": "local_disposable_emulator_only",
                  "upgrade": "passed", "field_release": "not_approved"}
        with (output / "LOCAL_SIGNED_UPGRADE.json").open("x", encoding="utf-8") as stream:
            json.dump(record, stream, sort_keys=True, indent=2)
            stream.write("\n")
    return record


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("previous", type=Path)
    parser.add_argument("candidate", type=Path)
    for label in ("previous", "candidate"):
        parser.add_argument("--" + label + "-expected", nargs=4, required=True,
                            metavar=("SOURCE", "VERSION", "APP_SHA256", "TEST_SHA256"))
    parser.add_argument("--sdk", type=Path, required=True)
    parser.add_argument("--serial", required=True)
    parser.add_argument("--trusted-cert", required=True)
    parser.add_argument("--reviewed-policy", type=Path, required=True)
    parser.add_argument("--policy-sha256", required=True)
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    def identity(values):
        if not re.fullmatch(r"[1-9][0-9]{0,9}", values[1]):
            raise ValueError("invalid version")
        return (values[0], int(values[1]), values[2], values[3])
    try:
        policy = read_policy(args.reviewed_policy, args.policy_sha256)
        accept_upgrade(args.previous, args.candidate, args.sdk, args.serial,
                       identity(args.previous_expected), identity(args.candidate_expected),
                       args.trusted_cert.lower(), policy, args.policy_sha256, args.output)
    except (OSError, ValueError, TypeError, KeyError, subprocess.SubprocessError):
        print("BLOCKED: local signed upgrade; retain evidence and retry on a fresh emulator", file=sys.stderr)
        return 1
    print("PASS: reviewed local signed upgrade retained synthetic state; not field release approval")
    return 0


if __name__ == "__main__":
    sys.exit(main())
