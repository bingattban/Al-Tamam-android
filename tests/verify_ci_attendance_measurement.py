"""Regression contracts for dependent attendance and independent group balancing."""
import re
from pathlib import Path
import unittest
from ci_parallel_evidence import GROUPS, summarize, pair_record, record
from ci_device_partitions import partition
from verify_ci_advanced_batch2 import ENV, log_for
import json
import tempfile

ROOT=Path(__file__).resolve().parents[1]
DEVICE=ROOT/"app/src/androidTest/java/com/altamam/app"
ATT=(DEVICE/"RepositoryAttendanceChecks.kt").read_text()

class AttendanceMeasurement(unittest.TestCase):
    def test_dependent_sequence_and_timing_registry(self):
        self.assertEqual(GROUPS["attendance"],["RepositoryAttendanceChecks"])
        self.assertEqual(partition(GROUPS),15)
        self.assertIn("MembershipInstrumentationChecks",GROUPS["foundation"])
        self.assertNotIn("MembershipInstrumentationChecks",GROUPS["repository"])
        self.assertEqual(re.findall(r'completedSection\("([a-z-]+)"\)',ATT),
                         ["daily-rollover-correction","monthly-pagination","reports-import-exceptions",
                          "invalid-backup-fixtures","authorization-restore-recovery","audit-delete-restore",
                          "membership-bulk-integrity"])
        self.assertIn("CI_ATTENDANCE_TIMING:",(DEVICE/"FoundationInstrumentation.kt").read_text())

    def test_only_fixture_plaintext_reused(self):
        self.assertIn("val fixturePlaintext = SecurityUtils.decryptBackup(backup, passphrase)",ATT)
        for variable in ("malformed","badDateEnvelope","changedEnvelope"):
            self.assertIn(f"val {variable} = JSONObject(fixturePlaintext)",ATT)
        self.assertIn("SecurityUtils.encryptBackup(fixturePlaintext, shortPassphrase)",ATT)
        self.assertIn("val backupAudit = JSONObject(SecurityUtils.decryptBackup(backup, passphrase))",ATT)
        self.assertIn("SecurityUtils.decryptBackup(recoveryBytes, shortPassphrase)",ATT)
        for marker in ("repo.verifyBackup(tampered, passphrase)","repo.restoreEncryptedBackup(badRelations, passphrase, password)",
                       "repo.restoreEncryptedBackup(badDate, passphrase, password)",
                       "repo.restoreEncryptedBackup(changedAccountsBackup, passphrase, password)",
                       "repo.restoreEncryptedBackup(oldWeakBackup, shortPassphrase, password, shortPassphrase)",
                       'db.rawQuery("PRAGMA foreign_key_check", null)'):
            self.assertIn(marker,ATT)

    def test_verified_summary_preserves_coverage(self):
        with tempfile.TemporaryDirectory() as tmp:
            root=Path(tmp)/"pair";root.mkdir()
            for name in ("app.apk","test.apk","build-timing.log"):
                (root/name).write_text(name)
            (root/"identity.json").write_text(json.dumps(pair_record(root,ENV)))
            results=Path(tmp)/"results";results.mkdir()
            for name in GROUPS:
                log=Path(tmp)/f"{name}.log"
                contents=log_for(name)
                if name=="attendance":
                    contents+="\nCI_ATTENDANCE_TIMING: monthly-pagination (42ms)"
                log.write_text(contents)
                record(root,name,log,results/f"altamam-shard-1-{name}",ENV)
            report=summarize(root,results,dict(ENV,GITHUB_STEP_SUMMARY=""))
            self.assertEqual(report["coverage"],15)
            self.assertEqual(len(report["group_check_ms"]),15)
            self.assertEqual(report["attendance_section_ms"],{"monthly-pagination":42})
