"""Offline tests: no Supabase CLI, credentials or PostgreSQL required."""
import json
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch

import run_cloud_sql_checks as runner
import schema_setup_plan as setup


class SchemaSetupPlanTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.directory = Path(self.tmp.name) / 'server'
        self.directory.mkdir()
        for path in setup.SOURCE.glob('*.sql'):
            shutil.copyfile(path, self.directory / path.name)

    def test_plan_preserves_order_and_separates_fixtures(self):
        plan = setup.verify_plan(self.directory)
        result = setup.review_manifest(plan)
        self.assertEqual(len(plan), 11)
        self.assertEqual([x['file'] for x in result['schema']],
                         ['schema'+suffix+'.sql' for suffix in runner.SUFFIXES])
        self.assertEqual([x['order'] for x in result['schema']], list(range(1,12)))
        self.assertTrue(all(x['file'].startswith('test_schema') for x in result['fixtures_never_deploy']))
        self.assertFalse(result['deployment_authorized'])
        self.assertEqual(result['mode'], 'offline-review-only')

    def test_modified_schema_rejected(self):
        with (self.directory/'schema.sql').open('ab') as f:
            f.write(b'\n-- modified')
        with self.assertRaisesRegex(RuntimeError, 'differs.*schema.sql'):
            setup.verify_plan(self.directory)

    def test_modified_fixture_rejected(self):
        with (self.directory/'test_schema.sql').open('ab') as f:
            f.write(b'\n-- modified')
        with self.assertRaisesRegex(RuntimeError, 'differs.*test_schema.sql'):
            setup.verify_plan(self.directory)

    def test_missing_and_extra_files_rejected(self):
        p = self.directory/'schema_history.sql'
        p.unlink()
        with self.assertRaisesRegex(RuntimeError, 'inventory'):
            setup.verify_plan(self.directory)
        shutil.copyfile(setup.SOURCE/p.name,p)
        (self.directory/'schema_extra.sql').touch()
        with self.assertRaisesRegex(RuntimeError, 'inventory'):
            setup.verify_plan(self.directory)

    def test_symlink_rejected_even_for_matching_bytes(self):
        p = self.directory/'schema.sql'
        p.unlink()
        p.symlink_to(setup.SOURCE/p.name)
        with self.assertRaisesRegex(RuntimeError,'Not a regular'):
            setup.verify_plan(self.directory)

    def test_verified_snapshot_survives_later_disk_change(self):
        plan = setup.verify_plan(self.directory)
        (self.directory/'schema.sql').write_bytes(b'changed')
        self.assertEqual(plan[0][0].content, (setup.SOURCE/'schema.sql').read_bytes())
        self.assertNotEqual(plan[0][0].content, (self.directory/'schema.sql').read_bytes())

    def test_runner_rejects_before_any_database_tool(self):
        with patch.object(runner,'verify_plan',side_effect=RuntimeError('bad plan')), \
             patch.object(runner,'find_bins') as find, patch.object(runner.subprocess,'run') as run:
            with self.assertRaisesRegex(RuntimeError,'bad plan'):
                runner.run_checks()
            find.assert_not_called()
            run.assert_not_called()

    def test_cli_only_reports_no_target_or_apply_options(self):
        command = [sys.executable, str(setup.SOURCE/'schema_setup_plan.py')]
        report = subprocess.run(command, capture_output=True, check=True, text=True)
        self.assertEqual(json.loads(report.stdout),setup.review_manifest(setup.verify_plan()))
        result = subprocess.run(command+['--apply'],capture_output=True,text=True)
        self.assertEqual(result.returncode,2)
        self.assertFalse(result.stdout)


if __name__ == '__main__':
    unittest.main()
