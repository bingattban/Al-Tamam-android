"""Phases 115–117: additive candidate scope and failure preservation."""
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest
from ci_timing_report import REQUIRED, collect, compare

ROOT = Path(__file__).resolve().parents[1]

class BuildCandidates(unittest.TestCase):
    def run_fixture(self, event, mode="debug", fail="", extra=()):
        with tempfile.TemporaryDirectory() as tmp:
            root=Path(tmp)
            (root/"tests").mkdir()
            shutil.copyfile(ROOT/"tests/run_android_build_checks.sh",root/"tests/run_android_build_checks.sh")
            shutil.copyfile(ROOT / "tests/check_build_integrity.py", root / "tests/check_build_integrity.py")
            shutil.copytree(ROOT / "gradle", root / "gradle")
            (root/"gradlew").write_text("""#!/bin/bash
printf '%s\\n' "$*" >> "$CALLS"
if [[ -n "$FAIL_TASK" && "$*" == *"$FAIL_TASK"* ]]; then exit 7; fi
""")
            env=dict(os.environ,CI="true",GITHUB_ACTIONS="true",GITHUB_EVENT_NAME=event,
                     CI_GRADLE_PROFILE="baseline",CI_BATCH_DEPENDENCIES="false",
                     CI_GRADLE_CONFIGURATION_CACHE="true",CI_GRADLE_OFFLINE_AFTER_REPORTS="true",
                     ANDROID_HOME=str(root/"sdk"),TMPDIR=tmp,CALLS=str(root/"calls"),FAIL_TASK=fail)
            proc=subprocess.run(["bash",str(root/"tests/run_android_build_checks.sh"),mode,*extra],
                                env=env,capture_output=True,text=True,timeout=20)
            return proc,(root/"calls").read_text().splitlines()

    def test_candidates_only_after_dependency_checks(self):
        p, calls=self.run_fixture("workflow_dispatch")
        self.assertEqual(p.returncode,0,p.stderr)
        self.assertEqual(len(calls),7)
        for call in calls[:5]:
            self.assertIn("--no-configuration-cache",call)
            self.assertNotIn("--offline",call)
        for call in calls[5:]:
            self.assertIn("--configuration-cache --configuration-cache-problems=fail",call)
            self.assertIn("--offline",call)
            self.assertNotIn("--no-configuration-cache",call)
        self.assertTrue(all("--no-build-cache" in call for call in calls))
        self.assertIn(":app:compileDebugKotlin :app:lintDebug",calls[5])
        self.assertIn(":app:assembleDebug :app:assembleDebugAndroidTest",calls[6])

    def test_other_modes_unchanged(self):
        for event,mode,extra in (("pull_request","debug",()),("push","debug",()),
                                 ("workflow_dispatch","probe",()),("workflow_dispatch","normal",()),
                                 ("workflow_dispatch","release",()),("workflow_dispatch","debug",("--offline",))):
            with self.subTest(event=event,mode=mode,extra=extra):
                p,calls=self.run_fixture(event,mode,extra=extra)
                self.assertEqual(p.returncode,0,p.stderr)
                self.assertTrue(all("--no-configuration-cache" in c for c in calls))
                self.assertFalse(any("--configuration-cache-problems=fail" in c for c in calls))

    def test_no_fallback_when_candidate_fails(self):
        p,calls=self.run_fixture("workflow_dispatch",fail=":app:lintDebug")
        self.assertNotEqual(p.returncode,0)
        self.assertEqual(len(calls),6)
        self.assertFalse(any(":app:assembleDebug" in c for c in calls))
        p,calls=self.run_fixture("workflow_dispatch",fail=":app:assembleDebug")
        self.assertNotEqual(p.returncode,0)
        self.assertEqual(len(calls),7)

    def test_timing_separates_modes(self):
        log="\n".join(f"CI_TIMING {name} 1.000 seconds" for name in REQUIRED)
        env=dict(GITHUB_SHA="a"*40,GITHUB_RUN_ATTEMPT="1",ImageVersion="fixture")
        rows=[collect(log,dict(env,GITHUB_RUN_ID=str(i))) for i in range(3)]
        self.assertEqual(compare(rows)["runs"],3)
        for flags in ("true offline_after_reports=false","false offline_after_reports=true"):
            alternate=collect(log+"\nCI_GRADLE_EXPERIMENT configuration_cache="+flags,dict(env,GITHUB_RUN_ID="3"))
            with self.assertRaises(ValueError):
                compare(rows[:2]+[alternate])

    def test_workflow_keeps_gates_and_cache_exclusion(self):
        text=(ROOT/".github/workflows/android-acceptance.yml").read_text()
        self.assertIn("caches/build-cache-1",text)
        self.assertNotIn("cache-encryption-key:",text)
        self.assertIn("cache-read-only:",text)
        self.assertIn("wait_ci_gates.py --parallel",text)
        self.assertIn("ci_parallel_evidence.py aggregate",text)
        self.assertIn("sha256sum -c SHA256SUMS.txt",text)
        self.assertFalse((ROOT/"tests/CI_OBSERVABILITY.md").exists())
