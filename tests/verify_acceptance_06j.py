"""Source-level acceptance isolation and clean delivery regression checks."""
from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[1]


class AcceptanceIsolation(unittest.TestCase):
    def test_normal_application_id_remains_unchanged(self):
        gradle = (ROOT / 'app/build.gradle.kts').read_text()
        self.assertIn('applicationId = "com.altamam.app"', gradle)
        self.assertEqual(gradle.count('applicationIdSuffix'), 1)
        self.assertRegex(gradle, r'debug\s*\{\s*if \(acceptanceSandbox\) applicationIdSuffix = "\.acceptance"\s*\}')

    def test_probe_always_uses_isolated_debug_id(self):
        gradle = (ROOT / 'app/build.gradle.kts').read_text()
        self.assertIn('val acceptanceSandbox = sqlcipherProbe || providers.gradleProperty("acceptanceSandbox").orNull == "true"', gradle)

    def test_instrumentation_refuses_normal_package_before_checks(self):
        for directory, runner, first_check in (
            ('androidTest', 'FoundationInstrumentation', 'exerciseFreshDatabase()'),
            ('sqlcipherProbe', 'SqlcipherProbeInstrumentation', 'probe()'),
        ):
            with self.subTest(runner=runner):
                text = (ROOT / f'app/src/{directory}/java/com/altamam/app/{runner}.kt').read_text()
                gate = text.index('if (targetContext.packageName != "com.altamam.app.acceptance")')
                self.assertLess(gate, text.index(first_check, gate))
                self.assertIn('finish(Activity.RESULT_CANCELED, result)', text[gate:text.index(first_check, gate)])
                self.assertIn('return', text[gate:text.index(first_check, gate)])

    def test_build_runner_enables_sandbox_for_all_variant_tasks(self):
        text = (ROOT / 'tests/run_android_build_checks.sh').read_text()
        for task in ('lint', 'assemble', 'runtime-dependencies', 'test-dependencies'):
            self.assertIn(f'run {task} -PacceptanceSandbox=true', text)

    def test_source_package_has_one_cumulative_history_and_no_phase_documents(self):
        self.assertEqual(list(ROOT.glob('PHASE_*')), [])
        self.assertFalse((ROOT / 'tests/phase03f_report_identity_results.json').exists())
        self.assertEqual(sorted(p.relative_to(ROOT).as_posix() for p in ROOT.rglob('*.md') if p.is_file() and '.git' not in p.relative_to(ROOT).parts), ['README.md', 'server/CLOUD_SETUP_AR.md'])
        history = ROOT / 'DEVELOPMENT_HISTORY.txt'
        self.assertTrue(history.is_file())
        text = history.read_text(encoding='utf-8')
        import re
        phases = [int(n) for n in re.findall(r'^\[PHASE (\d+)\]', text, re.MULTILINE)]
        self.assertGreaterEqual(len(phases), 31)
        self.assertEqual(phases, list(range(1, len(phases) + 1)))
        self.assertIn('معايير الاعتماد والمتبقي', text)
        self.assertIn('قالب تحديث كل نسخة', text)

    def test_required_build_and_test_inputs_remain(self):
        for relative in ('gradlew', 'gradle/wrapper/gradle-wrapper.jar',
                         'gradle/wrapper/gradle-wrapper.properties', 'gradle/libs.versions.toml',
                         'app/build.gradle.kts', 'settings.gradle.kts', 'app/src/main/AndroidManifest.xml',
                         'app/src/androidTest/assets/schema_v1.sql', 'tests/fixtures/schema_v1.sql',
                         'tests/run_f_phase_checks.sh', 'tests/run_android_build_checks.sh'):
            self.assertTrue((ROOT / relative).is_file(), relative)
