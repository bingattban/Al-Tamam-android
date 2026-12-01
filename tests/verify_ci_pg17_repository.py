"""PG17 repository fallback: exercise actual workflow block with fake system tools."""
from pathlib import Path
import subprocess
import unittest

ROOT = Path(__file__).resolve().parents[1]


class Pg17RepositoryTests(unittest.TestCase):
    def fixture(self, *, ready=0, available=0, fingerprint='B97B0AFCAA1A47F044F244A07FCC7D46ACCC4CF8', update_fails=0):
        source=(ROOT/'.github/workflows/cloud-acceptance.yml').read_text()
        step=source.split('      - name: Verify PostgreSQL 17 staging compatibility prerequisites\n',1)[1]
        step=step.split('      - name:',1)[0].split('        run: |\n',1)[1]
        block='\n'.join(line[10:] for line in step.splitlines())
        start=block.index('pg17_ready() {')
        end=block.index('\n}',start)+2
        # Fake all privileged/network operations. Actual conditional, key
        # parsing, fail-closed behavior and retries are executed unchanged.
        stub=f"""
set -euo pipefail
probes=0
updates=0
pg17_ready() {{
  probes=$((probes+1))
  [[ {ready} == 1 || "$probes" -gt 1 ]]
}}
apt-cache() {{
  [[ {available} == 1 || "$updates" -ge 2 ]]
}}
curl() {{ echo CURL; }}
gpg() {{
  echo 'pub:::::::::'
  printf 'fpr:::::::::%s:\\n' '{fingerprint}'
}}
sudo() {{
  echo "SUDO:$*"
  if [[ "$1" == tee ]]; then cat; fi
  if [[ "$1" == apt-get && "$*" == *update ]]; then
    updates=$((updates+1))
    if [[ "$updates" == 2 && {update_fails} == 1 ]]; then return 100; fi
  fi
}}
sleep() {{ :; }}
"""
        return subprocess.run(['bash','-c',stub+block[:start]+block[end:]],
                              capture_output=True,text=True,timeout=10)

    def test_preinstalled_skips_all_setup(self):
        result=self.fixture(ready=1)
        self.assertEqual(result.returncode,0,result.stderr)
        self.assertNotIn('SUDO:',result.stdout)

    def test_available_package_uses_existing_sources(self):
        result=self.fixture(available=1)
        self.assertEqual(result.returncode,0,result.stderr)
        self.assertNotIn('CURL',result.stdout)
        self.assertIn('apt-get install -y --no-install-recommends postgresql-17',result.stdout)

    def test_missing_package_uses_signed_official_repository(self):
        result=self.fixture()
        self.assertEqual(result.returncode,0,result.stderr)
        self.assertIn('CURL',result.stdout)
        self.assertIn('altamam-pgdg.asc',result.stdout)
        self.assertEqual(result.stdout.count('apt-get -o Acquire::Retries=3'),2)
        self.assertIn('apt-get install -y --no-install-recommends postgresql-17',result.stdout)

    def test_wrong_fingerprint_and_failed_refresh_stop_install(self):
        for kwargs in (dict(fingerprint='0'*40),dict(update_fails=1)):
            with self.subTest(kwargs=kwargs):
                result=self.fixture(**kwargs)
                self.assertNotEqual(result.returncode,0)
                self.assertNotIn('apt-get install',result.stdout)


if __name__=='__main__':
    unittest.main()
