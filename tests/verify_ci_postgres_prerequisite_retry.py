"""Exercise the actual prerequisite retry block with synthetic apt and readiness."""
from pathlib import Path
import subprocess
import unittest

ROOT = Path(__file__).resolve().parents[1]


class PostgresPrerequisiteRetryTests(unittest.TestCase):
    def run_fixture(self, *, initially_ready=0, failures=0, final_ready=1, update_fail=0):
        source = (ROOT / '.github/workflows/cloud-acceptance.yml').read_text()
        step = source.split('      - name: Install isolated test prerequisites\n', 1)[1]
        step = step.split('      - name:', 1)[0].split('        run: |\n', 1)[1]
        block = '\n'.join(line[10:] for line in step.splitlines())
        # Replace only the readiness probe; execute the actual install/retry logic.
        start = block.index('pg_ready() {')
        end = block.index('\n}', start) + 2
        fixture = f'''
set -euo pipefail
probes=0
installs=0
pg_ready() {{
    probes=$((probes+1))
    echo "PROBE:$probes"
    if [[ "$probes" == 1 ]]; then
        [[ {initially_ready} == 1 ]]
    else
        [[ {final_ready} == 1 ]]
    fi
}}
sudo() {{
    [[ "$1" == apt-get ]] || return 99
    shift
    echo "APT:$*"
    if [[ "$*" == *update ]]; then
        return {update_fail}
    fi
    [[ "$*" == 'install -y --no-install-recommends postgresql-16 python3-psycopg python3-jwt python3-cryptography -o Acquire::Retries=3 -o Acquire::http::Timeout=30 -o Acquire::https::Timeout=30' ]] || return 99
    installs=$((installs+1))
    [[ "$installs" -gt {failures} ]]
}}
sleep() {{ echo "SLEEP:$1"; }}
'''
        return subprocess.run(['bash','-c',fixture+block[:start]+block[end:]],
                              capture_output=True,text=True,timeout=10)

    def test_ready_skips_install(self):
        result=self.run_fixture(initially_ready=1)
        self.assertEqual(result.returncode,0,result.stderr)
        self.assertNotIn('APT:',result.stdout)

    def test_transient_failure_retries_and_checks_readiness(self):
        result=self.run_fixture(failures=2)
        self.assertEqual(result.returncode,0,result.stderr)
        self.assertEqual(result.stdout.count('APT:install'),3)
        self.assertIn('SLEEP:10',result.stdout)
        self.assertIn('SLEEP:20',result.stdout)
        self.assertIn('PROBE:2',result.stdout)

    def test_exhaustion_update_failure_and_invalid_post_install_fail_closed(self):
        for kwargs, attempts in [(dict(failures=3),3),
                                  (dict(update_fail=100),0),
                                  (dict(final_ready=0),1)]:
            with self.subTest(kwargs=kwargs):
                result=self.run_fixture(**kwargs)
                self.assertNotEqual(result.returncode,0)
                self.assertEqual(result.stdout.count('APT:install'),attempts)


if __name__ == '__main__':
    unittest.main()
