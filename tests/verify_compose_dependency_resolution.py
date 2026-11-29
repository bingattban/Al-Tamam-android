import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]


class ComposeDependencyResolutionChecks(unittest.TestCase):
    def test_core_ktx_has_previously_buildable_minimum(self):
        build = (ROOT / "app/build.gradle.kts").read_text()
        self.assertIn('implementation("androidx.core:core-ktx:1.8.0")', build)
        self.assertNotIn('force("androidx.core:core-ktx:', build)
        self.assertNotIn('androidx.core:core-ktx:1.2.0', build)

    def test_compose_and_lifecycle_resolution_preserved(self):
        build = (ROOT / "app/build.gradle.kts").read_text()
        self.assertIn('compose = true', build)
        self.assertIn('implementation("androidx.compose.ui:ui:1.7.8")', build)
        self.assertIn('implementation("androidx.compose.foundation:foundation:1.7.8")', build)
        self.assertIn('implementation("androidx.compose.material3:material3:1.3.1")', build)
        self.assertNotIn('force("androidx.lifecycle:', build)


if __name__ == "__main__":
    unittest.main()
