import os
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest.mock import patch
import run_cloud_sql_checks as runner

ROOT = Path(__file__).resolve().parents[1]
MARKERS = ('PASS: 11 schema files and 11 SQL fixture suites',
           'PASS: real gateway normal/override, commit failure, rollback, contention and replay')

class CloudAcceptanceGateTests(unittest.TestCase):
    def test_selected_complete_toolchain_takes_precedence(self):
        with tempfile.TemporaryDirectory() as tmp:
            selected = Path(tmp)/'selected'; selected.mkdir()
            fallback = Path(tmp)/'fallback'; fallback.mkdir()
            for path in (selected, fallback):
                for name in runner.BINARIES:
                    p=path/name; p.touch(); p.chmod(0o700)
            def which(name):
                return str(selected/'initdb') if name=='initdb' else '/fake/pg_config'
            with patch.object(runner.shutil,'which',side_effect=which), patch.object(runner.subprocess,'run',return_value=subprocess.CompletedProcess([],0,str(fallback),'')):
                self.assertEqual(runner.find_bins({}),{n:str(selected/n) for n in runner.BINARIES})
                (selected/'psql').unlink()
                self.assertEqual(runner.find_bins({}),{n:str(fallback/n) for n in runner.BINARIES})

    def test_workflow_requires_real_gate_without_secrets_or_deployment(self):
        source=(ROOT/'.github/workflows/cloud-acceptance.yml').read_text()
        for required in ('ubuntu-24.04','postgresql-16 python3-psycopg','/usr/lib/postgresql/16/bin','permissions:\n  contents: read','persist-credentials: false','bash tests/run_cloud_acceptance.sh /usr/bin/python3','workflow_call:','workflow_dispatch:'):
            self.assertIn(required,source)
        for prohibited in ('pull_request_target','continue-on-error','secrets.','deploy','self-hosted'):
            self.assertNotIn(prohibited,source)

    def test_acceptance_rejects_missing_and_duplicate_markers_or_nonzero_exit(self):
        # A fake executable tests orchestration only, not database behavior.
        with tempfile.TemporaryDirectory() as tmp:
            path=Path(tmp)
            fake=path/'fake-python'; fake.write_text('''#!/bin/bash
if [[ $1 == -m ]]; then exit "${FAKE_HOST_EXIT:-0}"; fi
[[ "$*" == 'tests/run_cloud_sql_checks.py --with-gateway' ]] || exit 99
printf '%s\\n' "$FAKE_OUTPUT"
exit "${FAKE_DB_EXIT:-0}"
'''); fake.chmod(0o700)
            fake_id=path/'id'; fake_id.write_text('#!/bin/bash\necho 1000\n'); fake_id.chmod(0o700)
            for output,host_rc,db_rc,ok in [("\n".join(MARKERS),0,0,True),(MARKERS[0],0,0,False),("\n".join(MARKERS+(MARKERS[1],)),0,0,False),("\n".join(MARKERS),0,1,False),("\n".join(MARKERS),1,0,False)]:
                with self.subTest(output=output,host_rc=host_rc,db_rc=db_rc):
                    env=dict(os.environ,PATH=f'{path}:{os.environ["PATH"]}',FAKE_OUTPUT=output,FAKE_HOST_EXIT=str(host_rc),FAKE_DB_EXIT=str(db_rc))
                    result=subprocess.run(['bash',str(ROOT/'tests/run_cloud_acceptance.sh'),str(fake)],env=env,capture_output=True,text=True,timeout=10)
                    self.assertEqual(result.returncode==0,ok)
                    self.assertEqual('PASS: Cloud acceptance (' in result.stdout,ok)
                    if host_rc: self.assertNotIn(MARKERS[0],result.stdout)

if __name__=='__main__': unittest.main()
