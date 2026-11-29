"""Final rollout: exact PR coverage, retained full reference, no premature publication."""
import json
from pathlib import Path
import tempfile
import unittest
from ci_parallel_evidence import GROUPS, pair_record, record, prepare_pr, digest, summarize
from verify_ci_advanced_batch2 import ENV, log_for

ROOT = Path(__file__).resolve().parents[1]

class AdvancedFinal(unittest.TestCase):
    def test_pr_preparation_requires_all_current_shards(self):
        with tempfile.TemporaryDirectory() as tmp:
            base = Path(tmp)
            root = base/"pair"; root.mkdir()
            for name in ("app.apk","test.apk","build-timing.log"):
                (root/name).write_text(name)
            env = dict(ENV, GITHUB_EVENT_NAME="pull_request")
            (root/"identity.json").write_text(json.dumps(pair_record(root,env)))
            results=base/"results"; results.mkdir()
            for name in GROUPS:
                log=base/f"{name}.log"; log.write_text(log_for(name))
                record(root,name,log,results/f"altamam-shard-1-{name}",env)
            out=base/"out"
            for event in ("push","workflow_dispatch","unknown"):
                with self.subTest(event=event), self.assertRaises(ValueError):
                    prepare_pr(root,results,out,dict(env,GITHUB_EVENT_NAME=event))
                self.assertFalse(out.exists())
            missing=results/"altamam-shard-1-attendance"
            hidden=base/"held"; missing.rename(hidden)
            with self.assertRaises(ValueError):
                prepare_pr(root,results,out,env)
            self.assertFalse(out.exists())
            hidden.rename(missing)
            with self.assertRaises(ValueError):
                prepare_pr(root,results,out,dict(env,GITHUB_RUN_ATTEMPT="2"))
            self.assertFalse(out.exists())
            pair=prepare_pr(root,results,out,env)
            apk=out/"Al-Tamam-V8-Phase93-acceptance-debug.apk"
            self.assertEqual(digest(apk),pair["sha256"]["app.apk"])
            self.assertEqual((out/"SOURCE_COMMIT.txt").read_text().strip(),ENV["GITHUB_SHA"])
            self.assertEqual((out/"SHA256SUMS.txt").read_text().split()[0],digest(apk))
            self.assertEqual(summarize(root,results,env)["coverage"],15)

    def test_reference_mode_and_gate_order(self):
        source=(ROOT/".github/workflows/android-acceptance.yml").read_text()
        final=source.split("  android-test-apk:\n",1)[1]
        for name in ("Identify emulator cache scope","Android build, lint and isolated instrumentation",
                     "Record comparable acceptance timing"):
            self.assertIn("if: ${{ github.event_name != 'pull_request' }}",
                          final.split("name: "+name,1)[1].split("      - name:",1)[0])
        self.assertIn("if: ${{ github.event_name == 'pull_request' }}",
                      final.split("name: Prepare tested APK from verified PR evidence",1)[1].split("      - name:",1)[0])
        order=["wait_ci_gates.py --parallel","ci_parallel_evidence.py aggregate",
               "ci_parallel_evidence.py prepare-pr","sha256sum -c SHA256SUMS.txt",
               "Publish test APK only after all gates succeed"]
        self.assertEqual([final.index(k) for k in order],sorted(final.index(k) for k in order))
        self.assertIn("partition: [attendance, repository, foundation]",source)
        self.assertIn("fail-fast: false",source)
        self.assertIn("github.event_name == 'push' && github.ref == 'refs/heads/main'",final)

    def test_no_deleted_coverage_or_production_changes_in_policy(self):
        manifest=json.loads((ROOT/"tests/ci_device_partitions.json").read_text())
        self.assertEqual(manifest["status"],"parallel_pr_full_reference_main_and_manual")
        self.assertEqual(sum(len(v) for v in manifest["groups"].values()),15)
        self.assertEqual(manifest["groups"]["attendance"],["RepositoryAttendanceChecks"])
        runner=(ROOT/"tests/run_android_ci.sh").read_text()
        self.assertIn("python3 tests/verify_device_completion.py",runner)
        self.assertIn("python3 tests/ci_device_partitions.py",runner)
