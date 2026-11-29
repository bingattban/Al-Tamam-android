"""Verify single-build transfer and exact current-attempt partition aggregation."""
import json
from pathlib import Path
import re
import tempfile
import unittest
from ci_parallel_evidence import GROUPS, pair_record, verify_pair, record, aggregate, shard_log
from verify_device_completion import EXPECTED
from wait_ci_gates import REQUIRED, evaluate

ROOT = Path(__file__).resolve().parents[1]
ENV = {"GITHUB_SHA":"a"*40,"GITHUB_RUN_ID":"42","GITHUB_RUN_ATTEMPT":"1"}

def log_for(name):
    return "\n".join([line for check in GROUPS[name] for line in
        (f"CI_CHECK_START: {check}",f"CI_CHECK_PASS: {check} (1ms)")]
        + [f"PASS: device partition {name}","INSTRUMENTATION_CODE: -1"])

class ParallelEvidence(unittest.TestCase):
    def test_partition_registry_matches_kotlin(self):
        source = (ROOT/"app/src/androidTest/java/com/altamam/app/FoundationInstrumentation.kt").read_text()
        actual = {name:re.findall(r'"([^"]+)"', values)
                  for name,values in re.findall(r'^\s*"([^"]+)" to setOf\((.*)\)',source,re.M)}
        self.assertEqual(actual,GROUPS)
        self.assertEqual(sum(len(v) for v in actual.values()),len(EXPECTED))

    def test_pair_and_shards_fail_closed(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)/"pair"; root.mkdir()
            for name in ("app.apk","test.apk","build-timing.log"):
                (root/name).write_text(name)
            (root/"identity.json").write_text(json.dumps(pair_record(root,ENV)))
            verify_pair(root,ENV)
            results = Path(tmp)/"results"; results.mkdir()
            for name in GROUPS:
                log = Path(tmp)/f"{name}.log"; log.write_text(log_for(name))
                record(root,name,log,results/f"altamam-shard-1-{name}",ENV)
            self.assertEqual(aggregate(root,results,ENV),15)
            with self.assertRaises(ValueError):
                aggregate(root,results,dict(ENV,GITHUB_RUN_ATTEMPT="2"))
            (root/"app.apk").write_text("changed")
            with self.assertRaises(ValueError):
                aggregate(root,results,ENV)
            (root/"app.apk").write_text("app.apk")
            log = results/"altamam-shard-1-attendance"/"instrumentation.log"
            log.write_text(log.read_text()+"\nFAIL: fixture")
            with self.assertRaises(ValueError):
                aggregate(root,results,ENV)

    def test_shard_success_needs_exact_sequence_and_result(self):
        for name in GROUPS:
            text = log_for(name)
            self.assertEqual(shard_log(text,name),len(GROUPS[name]))
            for bad in (text.replace("INSTRUMENTATION_CODE: -1","INSTRUMENTATION_CODE: 0"),
                        text+"\n"+text,text.split("\n",1)[1],text+"\nINSTRUMENTATION_ABORTED"):
                with self.assertRaises(ValueError):
                    shard_log(bad,name)

    def test_workflow_builds_once_and_preserves_full_reference(self):
        source = (ROOT/".github/workflows/android-acceptance.yml").read_text()
        self.assertEqual(source.count("bash tests/build_ci_apk_pair.sh"),1)
        self.assertIn("partition: [attendance, repository, foundation]",source)
        self.assertIn("fail-fast: false",source)
        final = source.split("  android-test-apk:\n",1)[1]
        self.assertIn("CI_PREBUILT_DIR:",final)
        self.assertNotIn("CI_DEVICE_PARTITION:",final)
        self.assertIn("if: ${{ github.event_name != 'pull_request' }}",final)
        self.assertIn("if: ${{ github.event_name == 'pull_request' }}",final)
        self.assertLess(final.index("wait_ci_gates.py --parallel"),final.index("ci_parallel_evidence.py aggregate"))
        self.assertLess(final.index("ci_parallel_evidence.py aggregate"),final.index("Publish test APK only after all gates succeed"))
        required = REQUIRED+("android-build","android-device / attendance","android-device / repository","android-device / foundation")
        jobs = [dict(name=n,status="completed",conclusion="success",run_id=42,run_attempt=1) for n in required]
        self.assertEqual(evaluate(dict(jobs=jobs,total_count=len(jobs)),42,1,required),[])
        jobs[-1]["conclusion"]="failure"
        with self.assertRaises(ValueError):
            evaluate(dict(jobs=jobs,total_count=len(jobs)),42,1,required)
