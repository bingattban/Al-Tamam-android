from pathlib import Path
import re
import unittest

ROOT = Path(__file__).resolve().parents[1]
MAIN = ROOT / "app/src/main"
BUILD = (ROOT / "app/build.gradle.kts").read_text()

class ComposeBuildFix2(unittest.TestCase):
    def test_no_retired_activity_in_main_sources(self):
        for source in MAIN.rglob("*.kt"):
            self.assertNotEqual(source.name, "QuickAttendanceActivity.kt")
            self.assertNotRegex(source.read_text(), r"\bclass\s+QuickAttendanceActivity\b")
        self.assertNotIn("QuickAttendanceActivity", (MAIN / "AndroidManifest.xml").read_text())

    def test_no_calls_to_retired_view_helpers(self):
        removed = r"\bUiHelper\s*\.\s*(?:dp|createCard|applyFontTree|showDatePicker)\s*\("
        for source in MAIN.rglob("*.kt"):
            self.assertIsNone(re.search(removed, source.read_text()), str(source))

    def test_only_native_library_that_failed_strip_is_preserved(self):
        matches = re.findall(r'keepDebugSymbols\.add\("([^"\n]+)"\)', BUILD)
        self.assertEqual(matches, ["**/libandroidx.graphics.path.so"])
        self.assertNotIn('excludes.add("**/libandroidx.graphics.path.so")', BUILD)
        self.assertIn('implementation("androidx.core:core-ktx:1.8.0")', BUILD)

if __name__ == "__main__":
    unittest.main()
