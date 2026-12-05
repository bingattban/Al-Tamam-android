"""Offline isolation contract; real APK manifests are checked by build_cloud_pilot.sh."""
from pathlib import Path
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

    def test_overlay_replaces_local_startup_and_maintenance(self):
        root = ET.parse(ROOT / "app/src/cloudPilot/AndroidManifest.xml").getroot()
        self.assertEqual([node.get(ANDROID+"name") for node in root.findall("uses-permission")],
                         ["android.permission.INTERNET"])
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
        self.assertIn('packageName != "com.altamam.app.acceptance"', src)
        self.assertIn('const val PROJECT_REF = "bnrukkwolqxunaunuvfq"', src)
        self.assertIn('UUID.fromString("61883af5-7220-4a86-b0c7-811ad616163e")', src)
        self.assertIn('url.protocol == "https" && url.host == HOST', src)
        self.assertIn("url.openConnection(Proxy.NO_PROXY) as HttpsURLConnection", src)
        self.assertIn("FLAG_SECURE", src)
        self.assertIn("password.text.clear()", src)
        self.assertIn("adapter?.clear()", src)
        self.assertIn("ticket != generation", src)
        self.assertIn("loginForOrganization(name, secret, ORGANIZATION_ID)", src)
        self.assertIn("result.role == expectedRole", src)
        for forbidden in ("service_role", "sb_secret_", "getSharedPreferences", "AlTamamRepository",
                          "Log.", "printStackTrace", "intent.get", "HostnameVerifier", "TrustManager"):
            self.assertNotIn(forbidden, src)

    def test_build_checks_both_apks(self):
        script = (ROOT / "tests/build_cloud_pilot.sh").read_text()
        self.assertIn("-PacceptanceSandbox=true :app:assembleDebug", script)
        self.assertIn("-PacceptanceSandbox=true -PcloudPilot=true :app:lintDebug :app:assembleDebug", script)
        self.assertIn("Normal acceptance APK includes pilot network surface", script)
        self.assertIn("Pilot unexpectedly exposes local sign-in", script)
        self.assertIn("sha256sum Al-Tamam-Cloud-Pilot-debug.apk", script)


if __name__ == "__main__":
    unittest.main()
