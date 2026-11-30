"""Regression contracts for 106–108: parallel fresh SQL, evidence bytes, dependency reporting."""
import hashlib
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest
from ci_parallel_evidence import read_log

ROOT = Path(__file__).resolve().parents[1]

class Batch3(unittest.TestCase):
    def test_parallel_cloud_requires_both_and_exact_markers(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            fake = root/"python"
            fake.write_text("""#!/bin/bash
if [[ "$*" == 'tests/run_cloud_sql_checks.py --with-gateway --preflight-only' ]]; then exit 0; fi
if [[ "$1" == -m ]]; then echo HOST_EXECUTED; echo 'Ran 10 tests in 1.0s'; echo OK; exit "$HOST_RC"; fi
if [[ "$1" == tests/check_jwt_verifier.py ]]; then echo 'Ran 10 tests in 1.0s'; echo OK; exit 0; fi
[[ "$*" == 'tests/run_cloud_sql_checks.py --with-gateway' ]] || exit 99
echo DATABASE_EXECUTED
echo 'PASS: 11 schema files and 11 SQL fixture suites'
echo 'PASS: pilot role direct login and privilege screening'
echo 'PASS: transaction-local durability and timeout policy'
echo 'PASS: signed JWT gateway and live role/session denial'
if [[ "$MISSING" == 0 ]]; then
    echo 'PASS: real gateway normal/override, commit failure, rollback, contention and replay'
fi
exit "$DB_RC"
""")
            fake.chmod(0o700)
            uid = root/"id"; uid.write_text("#!/bin/bash\necho 1000\n"); uid.chmod(0o700)
            for host, db, missing in [(0,0,0),(1,0,0),(0,1,0),(1,1,0),(0,0,1)]:
                with self.subTest(host=host,db=db,missing=missing):
                    env = dict(os.environ, PATH=f"{root}:{os.environ['PATH']}",
                               HOST_RC=str(host), DB_RC=str(db), MISSING=str(missing))
                    proc = subprocess.run(["bash",str(ROOT/"tests/run_cloud_acceptance.sh"),str(fake),"--parallel"],
                                          env=env,capture_output=True,text=True,timeout=15)
                    self.assertIn("HOST_EXECUTED",proc.stdout)
                    self.assertIn("DATABASE_EXECUTED",proc.stdout)
                    self.assertEqual(proc.returncode == 0,host==db==missing==0)
                    self.assertEqual("PASS: Cloud acceptance (" in proc.stdout,host==db==missing==0)

    def test_log_byte_snapshot_and_bounds(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp)/"log"
            path.write_bytes(b"line\r\n")
            self.assertEqual(hashlib.sha256(read_log(path)).digest(),hashlib.sha256(b"line\r\n").digest())
            path.write_bytes(b"")
            with self.assertRaises(ValueError):
                read_log(path)
            path.write_bytes(b"x")
            link=Path(tmp)/"link"; link.symlink_to(path)
            with self.assertRaises(ValueError):
                read_log(link)
            with path.open("wb") as out:
                out.truncate(16*1024*1024+1)
            with self.assertRaises(ValueError):
                read_log(path)

    def test_batched_reports_fail_closed_and_keep_lint(self):
        with tempfile.TemporaryDirectory() as tmp:
            root=Path(tmp); (root/"tests").mkdir()
            shutil.copyfile(ROOT/"tests/run_android_build_checks.sh",root/"tests/run_android_build_checks.sh")
            shutil.copyfile(ROOT / "tests/check_build_integrity.py", root / "tests/check_build_integrity.py")
            shutil.copytree(ROOT / "gradle", root / "gradle")
            (root/"gradlew").write_text("""#!/bin/bash
printf '%s\\n' "$*" >> "$CALLS"
if [[ "$*" == *:app:ciAcceptanceDependencies* ]]; then
    for c in debugCompileClasspath debugRuntimeClasspath debugAndroidTestCompileClasspath debugAndroidTestRuntimeClasspath; do
        [[ "$c" == "$OMIT" ]] || echo "$c - dependency report"
    done
    if [[ "$FAILED" == 1 ]]; then echo 'dependency:1 FAILED'; fi
fi
exit 0
""")
            calls=root/"calls"
            env=dict(os.environ,CI="true",GITHUB_ACTIONS="true",CI_BATCH_DEPENDENCIES="true",
                     CI_GRADLE_PROFILE="baseline",ANDROID_HOME=str(root/"sdk"),CALLS=str(calls),TMPDIR=tmp)
            for omit,failed in [("",0),("debugRuntimeClasspath",0),("debugAndroidTestRuntimeClasspath",0),("",1)]:
                with self.subTest(omit=omit,failed=failed):
                    calls.unlink(missing_ok=True)
                    result=subprocess.run(["bash",str(root/"tests/run_android_build_checks.sh"),"debug"],
                                          env=dict(env,OMIT=omit,FAILED=str(failed)),
                                          capture_output=True,text=True,timeout=15)
                    command=calls.read_text()
                    self.assertIn(":app:ciAcceptanceDependencies",command)
                    self.assertEqual(result.returncode==0,not omit and not failed)
                    self.assertEqual(":app:lintDebug" in command,not omit and not failed)
                    self.assertEqual(":app:assembleDebugAndroidTest" in command,not omit and not failed)
                    if not omit and not failed:
                        self.assertEqual(len(command.splitlines()),4)

    def test_build_report_configuration_and_transfer_scope(self):
        gradle=(ROOT/"tests/ci_dependency_reports.gradle").read_text()
        self.assertIn("DependencyReportTask",gradle)
        self.assertIn("report.setConfigurations",gradle)
        for name in ("debugCompileClasspath","debugRuntimeClasspath","debugAndroidTestCompileClasspath","debugAndroidTestRuntimeClasspath"):
            self.assertEqual(gradle.count(name),1)
        workflow=(ROOT/".github/workflows/android-acceptance.yml").read_text()
        self.assertIn("separate_dependency_reports:",workflow)
        self.assertEqual(workflow.count("compression-level: 0"),2)
        self.assertIn("sha256sum -c SHA256SUMS.txt",workflow)
        self.assertIn("ci_parallel_evidence.py aggregate",workflow)
