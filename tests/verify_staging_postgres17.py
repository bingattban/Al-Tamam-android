"""The staging server uses PostgreSQL 17; preserve the original 16 gate."""
from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[1]


class StagingPostgres17Tests(unittest.TestCase):
    def test_both_versions_are_mandatory_in_same_job(self):
        source = (ROOT / '.github/workflows/cloud-acceptance.yml').read_text()
        steps = source.split('      - name: ')
        names = [s.splitlines()[0] for s in steps[1:]]
        expected = ['Install isolated test prerequisites',
                    'Run host and real PostgreSQL acceptance gates',
                    'Run isolated migration rehearsal and verify evidence',
                    'Verify PostgreSQL 17 staging compatibility prerequisites',
                    'Run full isolated PostgreSQL 17 compatibility acceptance',
                    'Run isolated migration rehearsal on PostgreSQL 17']
        self.assertEqual([names.index(n) for n in expected],
                         sorted(names.index(n) for n in expected))
        self.assertEqual(source.count('bash tests/run_cloud_acceptance.sh /usr/bin/python3 --parallel'), 2)
        self.assertEqual(source.count('bash tests/run_local_migration_acceptance.sh'), 2)
        self.assertNotIn('continue-on-error', source)
        for name in expected[-2:]:
            step = steps[names.index(name)+1]
            self.assertIn('/usr/lib/postgresql/17/bin:', step)
            self.assertIn('test "$(command -v "$tool")" = "/usr/lib/postgresql/17/bin/$tool"', step)
            self.assertIn(r"\(PostgreSQL\) 17\.", step)
            self.assertNotIn('if:',step)
        pre = steps[names.index(expected[-3])+1]
        self.assertIn('for attempt in 1 2 3',pre)
        self.assertIn('apt-get install -y --no-install-recommends postgresql-17',pre)
        self.assertIn('pg17_ready',pre)
        self.assertIn('exit 1',pre)
        self.assertNotIn('supabase.co',source)
        self.assertNotIn('secrets.',source)


if __name__ == '__main__':
    unittest.main()
