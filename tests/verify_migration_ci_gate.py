"""Require the real migration rehearsal as part of cloud acceptance, not a substitute."""
from pathlib import Path
import os
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[1]

class MigrationCIGate(unittest.TestCase):
    def test_required_workflow_step_and_interpreter(self):
        workflow = (ROOT / '.github/workflows/cloud-acceptance.yml').read_text()
        self.assertLess(workflow.index('bash tests/run_cloud_acceptance.sh /usr/bin/python3'),
                        workflow.index('bash tests/run_local_migration_acceptance.sh'))
        step = workflow.split('name: Run isolated migration rehearsal and verify evidence', 1)[1]
        self.assertIn('ALTAMAM_MIGRATION_PYTHON=/usr/bin/python3', step)
        self.assertNotIn('continue-on-error', workflow)
        self.assertNotIn('if:', step)
        for name in ('run_local_migration_acceptance.sh', 'run_migration_review_bridge.sh'):
            script = (ROOT / 'tests' / name).read_text()
            self.assertIn('set -euo pipefail', script)
            self.assertIn('python_bin="${ALTAMAM_MIGRATION_PYTHON:-python3}"', script)
        bridge = (ROOT / 'tests/run_migration_review_bridge.sh').read_text()
        for command in ('tests/run_migration_postgres_rehearsal.py --preflight-only',
                        'tests/verify_migration_review_bridge.py kotlin',
                        'tests/run_migration_postgres_rehearsal.py -- kotlin'):
            self.assertIn('"$python_bin" ' + command, bridge)

    def test_preflight_failure_stops_before_compilation(self):
        # Synthetic interpreter failure verifies orchestration only.
        with tempfile.TemporaryDirectory() as directory:
            fake = Path(directory) / 'python'
            fake.write_text('#!/bin/bash\nprintf "%s\\n" "$*"\nexit 27\n')
            fake.chmod(0o700)
            env = dict(os.environ, ALTAMAM_MIGRATION_PYTHON=str(fake))
            result = subprocess.run(['bash', str(ROOT / 'tests/run_migration_review_bridge.sh'), '--postgres-rehearsal'],
                                    env=env, capture_output=True, text=True, timeout=15)
            self.assertEqual(result.returncode, 27)
            self.assertEqual(result.stdout.strip(), 'tests/run_migration_postgres_rehearsal.py --preflight-only')
            self.assertNotIn('PASS:', result.stdout)

if __name__ == '__main__':
    unittest.main()
