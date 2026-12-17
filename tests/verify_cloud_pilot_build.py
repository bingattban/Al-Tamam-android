"""Offline isolation contract; real APK manifests are checked by build_cloud_pilot.sh."""
from pathlib import Path
import hashlib
import os
import subprocess
import sys
import tempfile
import warnings
import zipfile
import unittest
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[1]
ANDROID = "{http://schemas.android.com/apk/res/android}"
TOOLS = "{http://schemas.android.com/tools}"


class CloudPilotBuild(unittest.TestCase):
    def test_opt_in_and_production_isolation(self):
        gradle = (ROOT / "app/build.gradle.kts").read_text()
        self.assertIn('val cloudPilot = providers.gradleProperty("cloudPilot").orNull == "true"', gradle)
        self.assertIn("require(acceptanceSandbox && !sqlcipherProbe && !officialSigning && !keystorePropsFile.exists())", gradle)
        self.assertIn('sourceSets.getByName("debug").manifest.srcFile("src/cloudPilot/AndroidManifest.xml")', gradle)
        self.assertIn('sourceSets.getByName("debug").kotlin.directories += "src/cloudPilot/java"', gradle)
        self.assertNotIn("cloudPilot", (ROOT / "app/src/main/AndroidManifest.xml").read_text())
        self.assertNotIn("android.permission.INTERNET", (ROOT / "app/src/main/AndroidManifest.xml").read_text())
        self.assertFalse((ROOT / "app/src/main/java/com/altamam/app/pilot/CloudPilotActivity.kt").exists())

    def test_public_config_is_pilot_only(self):
        gradle = (ROOT / "app/build.gradle.kts").read_text()
        src = (ROOT / "app/src/cloudPilot/java/com/altamam/app/pilot/CloudPilotActivity.kt").read_text()
        workflow = (ROOT / ".github/workflows/cloud-pilot-build.yml").read_text()
        script = (ROOT / "tests/build_cloud_pilot.sh").read_text()
        self.assertIn('if (cloudPilot) providers.environmentVariable("ALTAMAM_PILOT_URL")', gradle)
        self.assertIn('if (cloudPilot) providers.environmentVariable("ALTAMAM_PILOT_PUBLISHABLE_KEY")', gradle)
        self.assertIn('pilotUrl == "https://mdsgceocupnlqawyfael.supabase.co"', gradle)
        self.assertIn('Regex("sb_publishable_[A-Za-z0-9_-]{16,256}").matches(pilotKey)', gradle)
        self.assertIn('buildTypes.getByName("debug").resValue("string", "pilot_embedded_publishable_key", if (pilotConfigured) pilotKey else "manual")', gradle)
        self.assertRegex(gradle, r'debug\s*\{\s*if \(acceptanceSandbox\) applicationIdSuffix = "\.acceptance"\s*\}')
        self.assertIn('getString(R.string.pilot_embedded_publishable_key)', src)
        self.assertIn('embeddedKey && CloudServerConfig.validate(PROJECT_REF, bundled) == null', src)
        self.assertIn('keyInput.isEnabled = login.isEnabled && !embeddedKey', src)
        self.assertIn('ALTAMAM_PILOT_URL: ${{ vars.SUPABASE_URL }}', workflow)
        self.assertIn('ALTAMAM_PILOT_PUBLISHABLE_KEY: ${{ vars.SUPABASE_PUBLISHABLE_KEY }}', workflow)
        self.assertNotIn('secrets.', workflow)
        self.assertIn('Normal acceptance APK includes pilot configuration', script)
        self.assertIn('CLOUD_PILOT_EMBEDDED_PUBLIC_CONFIG_MATCH', script)

    def test_required_config_does_not_fall_back_to_manual(self):
        result = subprocess.run(["bash", str(ROOT / "tests/build_cloud_pilot.sh")],
                                env={**os.environ, "ALTAMAM_PILOT_REQUIRE_CONFIG": "true",
                                     "ALTAMAM_PILOT_URL": "", "ALTAMAM_PILOT_PUBLISHABLE_KEY": ""},
                                capture_output=True, text=True, timeout=10)
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("Required Cloud Pilot public configuration is missing", result.stderr)
        workflow = (ROOT / ".github/workflows/cloud-pilot-build.yml").read_text()
        self.assertIn("require_embedded_config:", workflow)
        self.assertIn("default: true", workflow)

    def test_bad_public_config_rejected_before_build(self):
        for url, key in (
            ("https://mdsgceocupnlqawyfael.supabase.co", ""),
            ("", "sb_publishable_" + "a"*32),
            ("https://wrong.example", "sb_publishable_" + "a"*32),
            ("https://mdsgceocupnlqawyfael.supabase.co", "sb_secret_" + "a"*32),
        ):
            result = subprocess.run(["bash", str(ROOT / "tests/build_cloud_pilot.sh")],
                                    env={**os.environ, "ALTAMAM_PILOT_REQUIRE_CONFIG": "false", "ALTAMAM_PILOT_URL": url,
                                         "ALTAMAM_PILOT_PUBLISHABLE_KEY": key},
                                    capture_output=True, text=True, timeout=10)
            self.assertNotEqual(result.returncode, 0)
            self.assertIn("Invalid Cloud Pilot public configuration", result.stderr)
            if key:
                self.assertNotIn(key, result.stderr)

    def test_overlay_replaces_local_startup_and_maintenance(self):
        root = ET.parse(ROOT / "app/src/cloudPilot/AndroidManifest.xml").getroot()
        self.assertEqual([node.get(ANDROID+"name") for node in root.findall("uses-permission")],
                         ["android.permission.INTERNET", "android.permission.ACCESS_NETWORK_STATE"])
        app = root.find("application")
        self.assertEqual(app.get(ANDROID+"name"), "android.app.Application")
        self.assertEqual(app.get(ANDROID+"allowBackup"), "false")
        self.assertEqual(app.get(ANDROID+"usesCleartextTraffic"), "false")
        for tag, name in (("activity", ".ui.LoginActivity"), ("service", ".util.DailyBackupJobService"),
                          ("receiver", ".util.MidnightRolloverReceiver")):
            self.assertTrue(any(e.get(ANDROID+"name") == name and e.get(TOOLS+"node") == "remove"
                                for e in app.findall(tag)))
        pilot = next(e for e in app.findall("activity") if e.get(ANDROID+"name") == ".pilot.CloudPilotActivity")
        self.assertEqual(pilot.get(ANDROID+"exported"), "true")

    def test_fixed_network_scope_and_memory_only_credentials(self):
        src = (ROOT / "app/src/cloudPilot/java/com/altamam/app/pilot/CloudPilotActivity.kt").read_text()
        self.assertIn('packageName != "com.altamam.app.cloudpilot"', src)
        self.assertNotIn('packageName != "com.altamam.app.acceptance"', src)
        gradle = (ROOT / "app/build.gradle.kts").read_text()
        self.assertIn('if (cloudPilot) variant.applicationId.set("com.altamam.app.cloudpilot")', gradle)
        script = (ROOT / "tests/build_cloud_pilot.sh").read_text()
        self.assertIn('grep -F "package: name=\'com.altamam.app.acceptance\'" "$out/normal.txt"', script)
        self.assertIn('grep -F "package: name=\'com.altamam.app.cloudpilot\'" "$out/pilot.txt"', script)
        self.assertIn('checkSelfPermission(Manifest.permission.ACCESS_NETWORK_STATE)', src)
        self.assertIn('const val PROJECT_REF = "mdsgceocupnlqawyfael"', src)
        self.assertIn('UUID.fromString("b6b6027f-2dcf-4d22-a148-3580042c2594")', src)
        self.assertIn('UUID.fromString("1d716dd8-65d1-4f1d-a1a3-c0d2e5fc1d19")', src)
        self.assertIn('UUID.fromString("3f8203fc-d892-4898-88a9-d4cb829323fc")', src)
        self.assertIn('UUID.fromString("e429d37c-7fa6-4eef-9ef7-4ce7c62b01e8")', src)
        self.assertIn('UUID.fromString("c95134c9-07b1-4f9b-a263-554b7f95c763")', src)
        # The retired staging host and its fixture identities must not be accepted.
        self.assertNotIn('bnrukkwolqxunaunuvfq', src)
        self.assertNotIn('61883af5-7220-4a86-b0c7-811ad616163e', src)
        self.assertNotIn('435fb481-b7a9-4387-8f1d-0957f8efcac1', src)
        self.assertNotIn('90a86a76-54c4-4899-9be6-091db53387cf', src)
        self.assertNotIn('fd28ae11-73e6-45ef-987b-2f6e0b736eda', src)
        self.assertNotIn('2c9bed96-ca94-4219-a39d-32c4fa40cfc8', src)
        self.assertIn('url.protocol == "https" && url.host == HOST', src)
        self.assertIn("url.openConnection(Proxy.NO_PROXY) as HttpsURLConnection", src)
        self.assertIn("FLAG_SECURE", src)
        self.assertIn("password.text.clear()", src)
        self.assertIn("adapter?.clear()", src)
        self.assertIn("ticket != generation", src)
        self.assertIn("loginForOrganization(name, secret, ORGANIZATION_ID)", src)
        self.assertIn("result.role == expectedRole", src)
        self.assertIn("roleChoice.selectedItemPosition", src)
        self.assertIn("CloudProvisioningPolicy.candidateEmail(name)", src)
        self.assertIn("roleChoice.isEnabled = login.isEnabled", src)
        self.assertIn("result.organizationId == ORGANIZATION_ID && result.role == expectedRole", src)
        for retired_name in ('"pilotroot"', '"pilotadmin"', '"pilotsupervisor"'):
            self.assertNotIn(retired_name, src)
        for forbidden in ("service_role", "sb_secret_", "getSharedPreferences", "AlTamamRepository",
                          "Log.", "printStackTrace", "intent.get", "HostnameVerifier", "TrustManager"):
            self.assertNotIn(forbidden, src)

    def test_phone_checklist_is_session_local_and_operation_specific(self):
        src = (ROOT / "app/src/cloudPilot/java/com/altamam/app/pilot/CloudPilotActivity.kt").read_text()
        for step in ("LOGIN", "REFRESH", "REVALIDATE", "SCOPE", "ROSTER", "DAILY", "LOGOUT"):
            self.assertIn("Step." + step, src)
        self.assertIn("private val passed = mutableSetOf<Step>()", src)
        self.assertIn("passed.size == Step.entries.size", src)
        self.assertIn("passed.remove(Step.REVALIDATE)", src)
        self.assertIn("passed.remove(Step.SCOPE)", src)
        self.assertIn("Step.REVALIDATE -> if (Step.REFRESH in passed) {", src)
        self.assertIn("Step.SCOPE -> if (Step.REVALIDATE in passed) { passed.remove(Step.ROSTER); passed.remove(Step.DAILY); passed.add(step) }", src)
        self.assertIn("Step.ROSTER -> if (Step.SCOPE in passed) { passed.remove(Step.DAILY); passed.add(step) }", src)
        revalidate = src.split("Step.REVALIDATE -> if (Step.REFRESH in passed) {", 1)[1].split("Step.SCOPE ->", 1)[0]
        self.assertIn("passed.remove(Step.SCOPE)", revalidate)
        gates = src.split("private fun canOperate(step: Step)", 1)[1].split("private fun updateButtons()", 1)[0]
        for gate in ("Step.LOGIN -> false", "Step.REFRESH -> Step.LOGIN in passed",
                     "Step.REVALIDATE -> Step.REFRESH in passed",
                     "Step.SCOPE -> Step.REVALIDATE in passed", "Step.ROSTER -> Step.SCOPE in passed", "Step.DAILY -> Step.ROSTER in passed", "Step.LOGOUT -> true"):
            self.assertIn(gate, gates)
        for button, step in (("refresh", "REFRESH"), ("revalidate", "REVALIDATE"),
                             ("scope", "SCOPE"), ("roster", "ROSTER"), ("daily", "DAILY"), ("logout", "LOGOUT")):
            self.assertIn(f"{button}.isEnabled = active && canOperate(Step.{step})", src)
        self.assertIn("if (!foreground || busy || !canOperate(step)) return", src)
        signin = src.split("private fun signIn()", 1)[1].split("private fun operate(", 1)[0]
        self.assertLess(signin.index("resetChecklist()"), signin.index("if (role == null"))
        self.assertIn("submit(candidate, Step.LOGIN)", src)
        self.assertIn("operate(Step.REFRESH) { it.refresh() }", src)
        self.assertIn("operate(Step.REVALIDATE) { it.revalidate() }", src)
        self.assertIn("operate(Step.SCOPE)", src)
        self.assertIn("operate(Step.ROSTER) { it.readActiveRoster(ORGANIZATION_ID, role) }", src)
        self.assertIn("operate(Step.DAILY) { it.readDailyBoard(ORGANIZATION_ID, role, day) }", src)
        self.assertIn("لا يوجد سجل تمام", src)
        self.assertIn('ZoneId.of("Asia/Aden")', src)
        self.assertIn("result.employees.map { it.id }.toSet() == expected", src)
        self.assertIn('rosterRows.text = ""', src)
        self.assertIn("operate(Step.LOGOUT) { it.logout() }", src)
        self.assertIn("step == Step.SCOPE", src)
        self.assertIn("step == Step.LOGOUT", src)
        self.assertIn("checklist = label(\"\").apply { isSaveEnabled = false }", src)
        self.assertIn("resetChecklist(role)", src)
        stopped = src.split("override fun onStop()", 1)[1].split("override fun onDestroy()", 1)[0]
        self.assertIn("resetChecklist()", stopped)
        rejected = src.split("is CloudAuthAdapter.Result.Rejected -> {", 1)[1]
        self.assertIn("discard(current)", rejected)
        self.assertIn("resetChecklist()", rejected)
        self.assertLess(src.index("if (ticket != generation"), src.index("markStep(step)", src.index("if (ticket != generation")))
        for forbidden in ("getSharedPreferences", "onSaveInstanceState", "ClipboardManager", "Intent.ACTION_SEND"):
            self.assertNotIn(forbidden, src)

    def test_default_network_loss_invalidates_pilot_session(self):
        src = (ROOT / "app/src/cloudPilot/java/com/altamam/app/pilot/CloudPilotActivity.kt").read_text()
        for marker in ("NET_CAPABILITY_INTERNET", "NET_CAPABILITY_VALIDATED",
                       "registerDefaultNetworkCallback(callback, Handler(mainLooper))",
                       "networkCallback === this", "override fun onLost(network: Network)",
                       "override fun onCapabilitiesChanged", "observedNetwork != null && network != observedNetwork",
                       "network == observedNetwork && !validated(capabilities)",
                       "next == null || next != observedNetwork",
                       "networkReady && !busy && adapter == null",
                       "networkReady && !busy && adapter != null"):
            self.assertIn(marker, src)
        invalidation = src.split("private fun invalidateNetworkSession()", 1)[1].split("private fun applyNetwork", 1)[0]
        for marker in ("generation++", "adapter?.clear()", "adapter = null",
                       "expectedRole = null", "password.text.clear()", "resetChecklist()"):
            self.assertIn(marker, invalidation)
        stop = src.split("override fun onStop()", 1)[1].split("override fun onDestroy()", 1)[0]
        self.assertIn("stopNetworkMonitor()", stop)
        self.assertIn("unregisterNetworkCallback(callback)", src)
        login = src.split("private fun signIn()", 1)[1].split("private fun operate", 1)[0]
        self.assertLess(login.index("inspectNetwork()"), login.index("loginForOrganization"))
        self.assertIn("!networkReady", login)
        submit = src.split("private fun submit(", 1)[1]
        self.assertLess(submit.index("inspectNetwork()"), submit.index("if (ticket != generation"))
        self.assertIn("!networkReady", submit)
        self.assertIn("editSave.isEnabled = false", src)
        self.assertNotIn("android.permission.ACCESS_NETWORK_STATE",
                         (ROOT / "app/src/main/AndroidManifest.xml").read_text())

    def test_expired_session_clears_pilot_and_blocks_operations(self):
        src = (ROOT / "app/src/cloudPilot/java/com/altamam/app/pilot/CloudPilotActivity.kt").read_text()
        expiry = src.split("private fun expireSession()", 1)[1].split("private fun ensureSessionCurrent()", 1)[0]
        for marker in ("cancelSessionExpiry()", "generation++", "adapter?.clear()", "adapter = null",
                       "expectedRole = null", "password.text.clear()", "resetChecklist()", "updateButtons()"):
            self.assertIn(marker, expiry)
        current = src.split("private fun ensureSessionCurrent()", 1)[1].split("private fun scheduleSessionExpiry()", 1)[0]
        self.assertIn("current.confirmedSessionRemainingMs() == null", current)
        self.assertIn("expireSession()", current)
        timer = src.split("private fun scheduleSessionExpiry()", 1)[1].split("private fun canOperate", 1)[0]
        self.assertIn("if (!foreground || busy || !networkReady) return", timer)
        self.assertIn("current.confirmedSessionRemainingMs()", timer)
        self.assertIn("sessionHandler.postDelayed(sessionExpiryCheck, minOf(remaining, 1_000L))", timer)
        self.assertIn("sessionHandler.removeCallbacks(sessionExpiryCheck)", src)
        for start, end in (("private fun invalidateNetworkSession()", "private fun applyNetwork"),
                           ("override fun onStop()", "override fun onDestroy()"),
                           ("override fun onDestroy()", "private fun cancelSessionExpiry()"),
                           ("private fun discard(current:", "private companion object")):
            self.assertIn("cancelSessionExpiry()", src.split(start, 1)[1].split(end, 1)[0])
        operate = src.split("private fun operate(", 1)[1].split("private fun submit(", 1)[0]
        self.assertLess(operate.index("!ensureSessionCurrent()"), operate.index("submit(current"))
        render = src.split("private fun renderEditReview()", 1)[1].split("private fun updateButtons()", 1)[0]
        self.assertLess(render.index("!ensureSessionCurrent()"), render.index("adapter?.reviewDailyEdit"))
        submit = src.split("private fun submit(", 1)[1].split("private fun discard(", 1)[0]
        self.assertLess(submit.index("cancelSessionExpiry()"), submit.index("worker.execute"))
        self.assertLess(submit.index("!ensureSessionCurrent()"), submit.index("when (result)"))
        self.assertIn("result != CloudAuthAdapter.Result.RemoteLogoutAccepted", submit)
        self.assertIn("scheduleSessionExpiry()", submit)
        self.assertIn("editSave.isEnabled = false", src)

    def test_daily_edit_review_has_no_live_write_activation(self):
        src = (ROOT / "app/src/cloudPilot/java/com/altamam/app/pilot/CloudPilotActivity.kt").read_text()
        self.assertIn("showEditReview(result)", src)
        self.assertIn("adapter?.reviewDailyEdit(board, employee.id, desired.id", src)
        self.assertIn("board.statuses.filter { !it.archived }", src)
        self.assertIn("clearEditReview()", src.split("private fun submit(",1)[1])
        self.assertIn("clearEditReview()", src.split("private fun resetChecklist(",1)[1].split("private fun markStep(",1)[0])
        self.assertIn("editSave.isEnabled = false", src)
        for forbidden in ("prepareReviewedEdit(", "prepareAttendanceEdit(", "/v1/attendance/edit", "AttendanceEditClient"):
            self.assertNotIn(forbidden, src)

    def test_build_checks_both_apks(self):
        script = (ROOT / "tests/build_cloud_pilot.sh").read_text()
        self.assertIn("-PacceptanceSandbox=true :app:assembleDebug", script)
        self.assertIn("-PacceptanceSandbox=true -PcloudPilot=true :app:lintDebug :app:assembleDebug", script)
        self.assertIn("Normal acceptance APK includes pilot network surface", script)
        self.assertIn("Pilot unexpectedly exposes local sign-in", script)
        self.assertIn('args+=("-PcloudPilotVersion=$pilot_version")', script)
        self.assertLess(script.index("-PacceptanceSandbox=true :app:assembleDebug"),
                        script.index('args+=("-PcloudPilotVersion=$pilot_version")'))
        self.assertIn("versionCode='${pilot_version:-1}'", script)
        self.assertIn("versionCode='1'", script)
        self.assertIn("sha256sum Al-Tamam-Cloud-Pilot-debug.apk SOURCE_COMMIT.txt > SHA256SUMS", script)
        self.assertIn("sha256sum -c SHA256SUMS", script)
        self.assertIn('source_commit=$(git rev-parse --verify HEAD)', script)
        self.assertIn('[[ "$source_commit" =~ ^[0-9a-f]{40}$ ]]', script)
        self.assertIn('[[ -n "${GITHUB_SHA:-}" && "$source_commit" != "$GITHUB_SHA" ]]', script)
        self.assertIn('[[ "$(git rev-parse --verify HEAD)" == "$source_commit" ]]', script)
        self.assertIn('> "$out/delivery/SOURCE_COMMIT.txt"', script)
        self.assertLess(script.index('source_commit=$(git rev-parse'), script.index('bash gradlew'))
        self.assertLess(script.index('sha256sum -c SHA256SUMS'), script.index('printf \'directory='))


    def test_real_delivery_gate_precedes_publication(self):
        script = (ROOT / "tests/build_cloud_pilot.sh").read_text()
        pack = 'python3 -m zipfile -c "$out/pilot-review.zip" Al-Tamam-Cloud-Pilot-debug.apk SOURCE_COMMIT.txt SHA256SUMS'
        gate = 'python3 server/cloud_pilot_verify_artifact.py "$out/pilot-review.zip" --expected-source "$source_commit"'
        self.assertIn("set -euo pipefail", script)
        self.assertLess(script.index("sha256sum -c SHA256SUMS"), script.index(pack))
        self.assertLess(script.index(pack), script.index(gate))
        self.assertLess(script.index(gate), script.index('rm -- "$out/pilot-review.zip"'))
        self.assertLess(script.index(gate), script.index("printf 'directory="))
        self.assertIn("CLOUD_PILOT_SOURCE_COMMIT=%s", script)

    def test_verifier_changes_trigger_pilot_ci(self):
        workflow = (ROOT / ".github/workflows/cloud-pilot-build.yml").read_text()
        self.assertIn("'server/cloud_pilot_verify_artifact.py'", workflow)


    def test_published_delivery_roundtrip_is_required(self):
        workflow = (ROOT / ".github/workflows/cloud-pilot-build.yml").read_text()
        script = (ROOT / "tests/download_cloud_pilot.sh").read_text()
        self.assertLess(workflow.index("actions/upload-artifact@"), workflow.index("run: bash tests/download_cloud_pilot.sh"))
        self.assertIn("id: upload_pilot", workflow)
        self.assertIn("steps.upload_pilot.outputs.artifact-id", workflow)
        self.assertIn("steps.upload_pilot.outputs.artifact-digest", workflow)
        self.assertIn("actions: read", workflow)
        self.assertIn("'tests/download_cloud_pilot.sh'", workflow)
        self.assertIn("set -euo pipefail", script)
        self.assertIn("/actions/artifacts/$ARTIFACT_ID/zip", script)
        self.assertIn("for attempt in 1 2 3 4; do", script)
        self.assertNotIn("continue-on-error", workflow)
        self.assertNotIn("actions: write", workflow)
        self.assertNotIn(" --location-trusted ", "\n".join(line for line in script.splitlines() if not line.lstrip().startswith("#")))
        verify = script.index('python3 server/cloud_pilot_verify_artifact.py "$archive" --expected-source "$GITHUB_SHA" --expected-archive-sha256 "$expected_digest"')
        extract = script.index('python3 -m zipfile -e "$archive"')
        compare = script.index('diff -r --no-dereference -- "$DELIVERY_DIR" "$review/files"')
        self.assertLess(verify, extract)
        self.assertLess(extract, compare)
        self.assertLess(compare, script.index("CLOUD_PILOT_PUBLISHED_CONTENT_MATCH"))

    def test_exact_download_retries_and_fails_closed(self):
        # Real Bash + verifier; fake curl/sleep prevent network and delays.
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            delivery = root / "delivery"
            delivery.mkdir()
            apk = b"synthetic APK bytes"
            source = b"a" * 40 + b"\n"
            names = ("Al-Tamam-Cloud-Pilot-debug.apk", "SOURCE_COMMIT.txt", "SHA256SUMS")
            sums = (f"{hashlib.sha256(apk).hexdigest()}  {names[0]}\n"
                    f"{hashlib.sha256(source).hexdigest()}  {names[1]}\n").encode()
            for name, data in zip(names, (apk, source, sums)):
                (delivery / name).write_bytes(data)
            archive = root / "fixture.zip"
            with zipfile.ZipFile(archive, "w") as bundle:
                for name in names:
                    bundle.write(delivery / name, name)
            digest = hashlib.sha256(archive.read_bytes()).hexdigest()
            bin_dir = root / "bin"
            bin_dir.mkdir()
            curl = bin_dir / "curl"
            curl.write_text("""#!/usr/bin/env python3
import os, pathlib, shutil, sys
p = pathlib.Path(os.environ["ATTEMPTS"])
count = int(p.read_text()) + 1 if p.exists() else 1
p.write_text(str(count))
assert sys.argv[-1] == "https://api.github.com/repos/fixture/repo/actions/artifacts/123/zip"
if count <= int(os.environ["FAIL_FIRST"]):
    sys.exit(22)
shutil.copyfile(os.environ["FIXTURE"], sys.argv[sys.argv.index("--output") + 1])
""")
            sleep = bin_dir / "sleep"
            sleep.write_text("#!/bin/sh\nexit 0\n")
            for file in (curl, sleep):
                file.chmod(0o700)
            attempts = root / "attempts"
            env = dict(os.environ, PATH=str(bin_dir) + os.pathsep + os.environ["PATH"],
                       ARTIFACT_ID="123", ARTIFACT_DIGEST=digest, GH_TOKEN="synthetic-token",
                       GITHUB_REPOSITORY="fixture/repo", GITHUB_SHA="a" * 40, DELIVERY_DIR=str(delivery),
                       ATTEMPTS=str(attempts), FIXTURE=str(archive))

            def run(fail_first, expected, count, **overrides):
                attempts.unlink(missing_ok=True)
                result = subprocess.run(["bash", str(ROOT / "tests/download_cloud_pilot.sh")],
                                        env={**env, "FAIL_FIRST": str(fail_first), **overrides},
                                        capture_output=True, text=True, timeout=15)
                self.assertEqual(result.returncode == 0, expected, result.stdout + result.stderr)
                self.assertEqual("CLOUD_PILOT_PUBLISHED_CONTENT_MATCH" in result.stdout, expected)
                self.assertEqual(int(attempts.read_text()) if attempts.exists() else 0, count)

            run(0, True, 1)
            run(2, True, 3, ARTIFACT_DIGEST="sha256:" + digest)
            run(4, False, 4)
            run(0, False, 1, ARTIFACT_DIGEST="b" * 64)
            run(0, False, 0, ARTIFACT_ID="not-an-id")
            (delivery / names[0]).write_bytes(b"altered original")
            run(0, False, 1)


class CloudPilotDelivery(unittest.TestCase):
    def test_offline_delivery_verifier(self):
        sys.path.insert(0, str(ROOT / "server"))
        try:
            import cloud_pilot_verify_artifact as verifier
        finally:
            sys.path.pop(0)
        commit = "a" * 40
        source = (commit + "\n").encode()
        apk = b"synthetic APK bytes"
        sums = (f"{hashlib.sha256(apk).hexdigest()}  {verifier.APK}\n"
                f"{hashlib.sha256(source).hexdigest()}  {verifier.SOURCE}\n").encode()
        entries = [(verifier.APK, apk), (verifier.SOURCE, source), (verifier.SUMS, sums)]
        with tempfile.TemporaryDirectory() as directory:
            archive = Path(directory) / "pilot.zip"

            def write(items):
                with warnings.catch_warnings():
                    warnings.simplefilter("ignore", UserWarning)
                    with zipfile.ZipFile(archive, "w") as bundle:
                        for name, data in items:
                            bundle.writestr(name, data)

            write(entries)
            archive_hash = hashlib.sha256(archive.read_bytes()).hexdigest()
            self.assertEqual(verifier.verify(archive, commit, archive_hash), hashlib.sha256(apk).hexdigest())
            with self.assertRaises(ValueError):
                verifier.verify(archive, "b" * 40)
            with self.assertRaises(ValueError):
                verifier.verify(archive, commit, "0" * 64)
            for invalid in (entries[:2], entries + [entries[0]],
                            entries + [("../unexpected", b"x")],
                            [(verifier.APK, b"changed"), *entries[1:]],
                            [*entries[:2], (verifier.SUMS, sums + b"extra\n")],
                            [entries[0], (verifier.SOURCE, b"b" * 40 + b"\n"), entries[2]]):
                write(invalid)
                with self.assertRaises(ValueError):
                    verifier.verify(archive, commit)


if __name__ == "__main__":
    unittest.main()
