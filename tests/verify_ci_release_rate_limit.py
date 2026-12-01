"""Exercise the Release-only HTTP 429 recovery against a fake Gradle process."""
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[1]


class ReleaseRateLimitTests(unittest.TestCase):
    def exercise(self, mode, *, ci=True, offline=False, variant='release'):
        with tempfile.TemporaryDirectory() as folder:
            root = Path(folder)
            (root / 'tests').mkdir()
            (root / 'bin').mkdir()
            for name in ('run_android_build_checks.sh', 'check_build_integrity.py'):
                shutil.copyfile(ROOT / 'tests' / name, root / 'tests' / name)
            shutil.copytree(ROOT / 'gradle/wrapper', root / 'gradle/wrapper')
            (root / 'bin/sleep').write_text('#!/bin/bash\nprintf "%s\\n" "$1" >> "$DELAYS"\n')
            (root / 'bin/sleep').chmod(0o755)
            (root / 'gradlew').write_text('''#!/bin/bash
printf '%s\\n' "$*" >> "$CALLS"
if [[ "$*" == *:app:lintRelease* && "$MODE" == lint ]]; then
    echo 'lint failure'; exit 1
fi
if [[ "$*" == *:app:assemble* ]]; then
    count=$(grep -c ':app:assemble' "$CALLS")
    if [[ "$MODE" == persistent || "$MODE" == wrong-task || "$MODE" == wrong-host || "$MODE" == wrong-status || ( "$MODE" == transient && "$count" == 1 ) ]]; then
        task=:app:produceReleaseComposeMapping
        host=repo.maven.apache.org
        status=429
        [[ "$MODE" != wrong-task ]] || task=:app:compileReleaseKotlin
        [[ "$MODE" != wrong-host ]] || host=example.invalid
        [[ "$MODE" != wrong-status ]] || status=404
        printf "Execution failed for task '%s'\\n" "$task"
        echo 'Could not resolve all files for configuration'
        printf "Could not HEAD 'https://%s/maven2/example.jar'. Received status code %s from server\\n" "$host" "$status"
        exit 1
    fi
fi
''')
            env = dict(os.environ, CI='true' if ci else 'false', GITHUB_ACTIONS='true' if ci else 'false',
                       ANDROID_HOME=str(root / 'sdk'), TMPDIR=folder, MODE=mode,
                       CALLS=str(root / 'calls'), DELAYS=str(root / 'delays'),
                       PATH=str(root / 'bin') + os.pathsep + os.environ['PATH'],
                       CI_BATCH_DEPENDENCIES='false', CI_GRADLE_PROFILE='baseline')
            args = ['bash', str(root / 'tests/run_android_build_checks.sh'), variant]
            if offline:
                args.append('--offline')
            proc = subprocess.run(args, env=env, capture_output=True, text=True, timeout=20)
            calls = (root / 'calls').read_text().splitlines()
            delays = (root / 'delays').read_text().splitlines() if (root / 'delays').exists() else []
            return proc, calls, delays

    def test_transient_429_retries_same_pinned_release_command(self):
        proc, calls, delays = self.exercise('transient')
        self.assertEqual(proc.returncode, 0, proc.stderr)
        self.assertEqual(delays, ['30'])
        self.assertEqual(len(calls), 7)
        self.assertEqual(calls[-2], calls[-1])
        self.assertIn(':app:assembleRelease', calls[-1])
        self.assertIn('PASS: assemble', proc.stdout)
        self.assertNotIn('--refresh-dependencies', '\n'.join(calls))

    def test_persistent_429_stops_after_two_retries(self):
        proc, calls, delays = self.exercise('persistent')
        self.assertNotEqual(proc.returncode, 0)
        self.assertEqual(delays, ['30', '60'])
        self.assertEqual(len(calls), 8)
        self.assertEqual(calls[-3:], [calls[-1]] * 3)
        self.assertNotIn('PASS: assemble', proc.stdout)

    def test_other_failures_and_modes_never_retry(self):
        cases = [('wrong-task', {}), ('wrong-host', {}), ('wrong-status', {}),
                 ('persistent', {'ci': False}), ('persistent', {'offline': True}),
                 ('persistent', {'variant': 'debug'}), ('lint', {})]
        for mode, options in cases:
            with self.subTest(mode=mode, options=options):
                proc, calls, delays = self.exercise(mode, **options)
                self.assertNotEqual(proc.returncode, 0)
                self.assertEqual(delays, [])
                self.assertNotIn('CI_RECOVERY:', proc.stderr)
                self.assertEqual(sum(':app:assemble' in c for c in calls), 0 if mode == 'lint' else 1)


if __name__ == '__main__':
    unittest.main()
