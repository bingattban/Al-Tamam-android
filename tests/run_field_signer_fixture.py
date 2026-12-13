"""Exercise the real Gradle field signing configuration with a disposable CI key."""
import hashlib
import os
from pathlib import Path
import re
import secrets
import shutil
import subprocess
import tempfile

from build_local_field_signed_pair import FIELD_NAMES, PRODUCTION_NAMES
from check_field_upgrade_preflight import compare, inspect, signer
from field_emulator_upgrade import run_on_fresh_emulator

ROOT = Path(__file__).resolve().parents[1]


def require_context(env):
    ref = env.get("GITHUB_REF", "")
    if (env.get("CI") != "true" or env.get("GITHUB_ACTIONS") != "true"
            or env.get("GITHUB_EVENT_NAME") != "pull_request"
            or env.get("GITHUB_REPOSITORY") != "bingattban/Al-Tamam-android"
            or not re.fullmatch(r"refs/pull/[1-9][0-9]*/merge", ref)
            or env.get("GITHUB_WORKFLOW_REF") !=
            f"bingattban/Al-Tamam-android/.github/workflows/field-signer-fixture.yml@{ref}"
            or any(env.get(name) for name in (*FIELD_NAMES, *PRODUCTION_NAMES,
                                             "ALTAMAM_FIELD_SIGNING", "ALTAMAM_FIELD_FIXTURE"))):
        raise ValueError("dedicated secret-free PR fixture required")


def run(*args, env=None):
    return subprocess.run(args, cwd=ROOT, env=env, check=True, capture_output=True,
                          timeout=1800).stdout


def build(env, tools, version, pin):
    run("bash", "./gradlew", "--no-daemon", "--no-build-cache",
        "--no-configuration-cache", "--console=plain", "-PacceptanceSandbox=true",
        "-PsqlcipherProbe=false", "-PcloudPilot=false", f"-PfieldPreviewVersion={version}",
        ":app:assembleDebug", ":app:assembleDebugAndroidTest", env=env)
    app = ROOT / "app/build/outputs/apk/debug/app-debug.apk"
    test = ROOT / "app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk"
    result = inspect(app, tools)
    if result != (version, pin):
        raise ValueError("unexpected field APK signer/version")
    if not test.is_file() or test.is_symlink():
        raise ValueError("missing instrumentation APK")
    if signer(run(str(tools / "apksigner"), "verify", "--verbose", "--print-certs",
                  str(test)).decode()) != pin:
        raise ValueError("instrumentation signer mismatch")
    rows = [line for line in run(str(tools / "aapt"), "dump", "badging", str(test)).decode().splitlines()
            if line.startswith("package:")]
    if len(rows) != 1 or not re.match(r"package: name='com\.altamam\.app\.acceptance\.test'(?:\s|$)", rows[0]):
        raise ValueError("instrumentation package mismatch")
    return result, hashlib.sha256(app.read_bytes()).hexdigest()


def main():
    try:
        env = dict(os.environ)
        require_context(env)
        if run("git", "rev-parse", "HEAD").decode().strip() != env["GITHUB_SHA"]:
            raise ValueError("source mismatch")
        if run("git", "status", "--porcelain", "--untracked-files=all").strip():
            raise ValueError("unclean checkout")
        tools = Path(env["ANDROID_HOME"]) / "build-tools/36.0.0"
        if not tools.is_absolute():
            raise ValueError("invalid Android tools path")
        run("python3", "tests/check_build_integrity.py", "wrapper")
        for folder in ("app/build/outputs/apk/debug", "app/build/outputs/apk/androidTest/debug"):
            if (ROOT / folder).exists() or (ROOT / folder).is_symlink():
                raise ValueError("stale APK output")
        with tempfile.TemporaryDirectory(prefix="altamam-field-fixture-", dir=env["RUNNER_TEMP"]) as tmp:
            key = Path(tmp) / "field-fixture.p12"
            password = secrets.token_hex(24)
            env.update(dict(zip(FIELD_NAMES, (str(key), password, "field-fixture", password))))
            env.update(ALTAMAM_FIELD_SIGNING="true", ALTAMAM_FIELD_FIXTURE="true")
            run("keytool", "-genkeypair", "-alias", "field-fixture", "-keyalg", "RSA",
                "-keysize", "2048", "-validity", "2", "-dname", "CN=Disposable CI Fixture",
                "-storetype", "PKCS12", "-keystore", str(key),
                "-storepass:env", FIELD_NAMES[1], env=env)
            key.chmod(0o600)
            cert = run("keytool", "-exportcert", "-alias", "field-fixture", "-keystore",
                       str(key), "-storepass:env", FIELD_NAMES[1], env=env)
            pin = hashlib.sha256(cert).hexdigest()
            old, old_hash = build(env, tools, 2, pin)
            old_app = Path(tmp) / "old-app.apk"
            old_test = Path(tmp) / "old-test.apk"
            shutil.copyfile(ROOT / "app/build/outputs/apk/debug/app-debug.apk", old_app)
            shutil.copyfile(ROOT / "app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk", old_test)
            new, new_hash = build(env, tools, 3, pin)
            if compare(old, new, pin) != (2, 3) or old_hash == new_hash:
                raise ValueError("fixture version continuity failed")
            new_app = ROOT / "app/build/outputs/apk/debug/app-debug.apk"
            new_test = ROOT / "app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk"
            key.unlink()
            for name in (*FIELD_NAMES, "ALTAMAM_FIELD_SIGNING", "ALTAMAM_FIELD_FIXTURE"):
                env.pop(name, None)
            run_on_fresh_emulator(old_app, old_test, new_app, new_test, tools,
                                  pin, old_hash, new_hash, Path(tmp))
        print("PASS: synthetic field signer continuity 2 -> 3; actual APK and test signatures verified")
        print("NOT_ACCEPTED: disposable certificate; not a field or production release")
        return 0
    except (OSError, ValueError, KeyError, subprocess.SubprocessError):
        print("FAIL: synthetic field signing fixture; no accepted artifact")
        return 1


if __name__ == "__main__":
    raise SystemExit(main())
