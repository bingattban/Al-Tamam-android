import os
from pathlib import Path
import unittest
from unittest.mock import patch
import run_cloud_sql_checks as gate

ROOT = Path(__file__).resolve().parents[1]

class CloudIntegrationGateTests(unittest.TestCase):
    def test_schema_and_fixture_order(self):
        self.assertEqual(gate.SUFFIXES, ('', '_history', '_sync', '_grant_sync', '_correction_sync', '_rollover_sync', '_pending_resolution', '_access_gate', '_session_dispatch', '_reminder_notes', '_edit_conflict'))
        for prefix in ('schema', 'test_schema'):
            self.assertEqual({p.name for p in (ROOT/'server').glob(prefix+'*.sql')},
                             {f'{prefix}{s}.sql' for s in gate.SUFFIXES})
        for suffix in gate.SUFFIXES:
            self.assertTrue((ROOT/'server'/f'test_schema{suffix}.sql').read_text().strip().endswith('rollback;'))

    def test_legacy_fixture_runs_before_retirement(self):
        script = (ROOT/'tests/run_cloud_sql_checks.py').read_text()
        first = script.index("if suffix == '_session_dispatch':")
        second = script.index("if suffix != '_session_dispatch':")
        self.assertLess(script.index("sql('-f', ROOT / 'server' / f'schema{suffix}.sql')"), first)
        self.assertLess(first, second)
        self.assertIn('fixture(suffix)', script[first:second])
        self.assertIn('fixture(suffix)', script[second:])
        self.assertLess(gate.SUFFIXES.index('_session_dispatch'), gate.SUFFIXES.index('_edit_conflict'))
        self.assertIn('sql(input=EMPTY_CHECK, text=True)', script)

    def test_environment_excludes_remote_credentials(self):
        with patch.dict(os.environ, {'PGHOST':'remote', 'PGPASSWORD':'secret', 'PGSERVICE':'production', 'PGOPTIONS':'bad', 'PATH':'/bin'}, clear=True):
            self.assertEqual(gate.clean_environment(), {'PATH':'/bin'})

    def test_runner_isolated_and_fail_closed(self):
        script = (ROOT/'tests/run_cloud_sql_checks.py').read_text()
        for expected in ("TemporaryDirectory(", "mode=0o700", "-h '' -k", "'-h', socket", "'-X'", "ON_ERROR_STOP=1", "finally:", "'immediate'", "sys.exit(1)"):
            self.assertIn(expected, script)
        self.assertIn('fixture leaked rows', gate.EMPTY_CHECK)
        self.assertIn('auth.uid()', gate.BOOTSTRAP)

    def test_custom_status_preserves_identity_and_history(self):
        sql = (ROOT/'server/schema_rollover_sync.sql').read_text()
        block = sql.split("elsif previous_code = 'custom_'", 1)[1].split('else\n',1)[0]
        self.assertIn('pg_catalog.left(prev.status_id::text,8)', block)
        self.assertIn('h.effective_date<=p_date-1', block)
        self.assertIn('next_status:=prev.status_id', block)
        self.assertNotIn('not s.archived', block)
        self.assertIn('h.status_id=next_status and h.effective_date<=p_date', sql)

    def test_custom_sql_fixtures(self):
        fixture = (ROOT/'server/test_schema_rollover_sync.sql').read_text()
        for term in ('archived custom carry failed', 'custom provenance missing', 'invalid custom code accepted',
                     'missing custom history accepted', 'rejected custom row persisted'):
            self.assertIn(term, fixture)

if __name__ == '__main__': unittest.main()
