"""Final CI audit: protected original tests, fail-closed evidence and measurement."""
from datetime import datetime
import hashlib
import json
import re
from pathlib import Path
import subprocess
import unittest
from ci_compare_observations import summarize
from ci_observe import ROLES
from ci_device_partitions import partition
from ci_parallel_evidence import GROUPS

ROOT=Path(__file__).resolve().parents[1]

def git_blob(data):
    return hashlib.sha1(b"blob "+str(len(data)).encode()+b"\0"+data).hexdigest()

def transition_inventory(protected, changes):
    """Apply only explicit old-to-new blob pins, never learn from working files."""
    effective = dict(protected)
    for path, entry in changes.items():
        if (path not in protected or set(entry) != {"previous", "current", "scope"}
                or entry["previous"] != protected[path]
                or not isinstance(entry["current"], str)
                or not re.fullmatch(r"[0-9a-f]{40}", entry["current"])
                or entry["current"] in (entry["previous"], "e69de29bb2d1d6434b8b29ae775ad8c2e48c5391")
                or entry["scope"] not in {
                    "migration-schema-and-catalog-fixtures",
                    "ci-and-acceptance-integration",
                    "cloud-schema-and-gateway-contracts",
                    "local-security-and-data-integrity-tests"}):
            raise ValueError("invalid protected inventory transition: " + path)
        effective[path] = entry["current"]
    return effective


class FinalAudit(unittest.TestCase):
    def test_original_suite_and_sql_bytes(self):
        historical = (ROOT/"tests/ci_final_protected_inventory.json").read_bytes()
        self.assertEqual(git_blob(historical), "c2a38fcff874a60832d942b4349d64fd77ba0db7")
        protected=json.loads(historical)["git_blob_sha1"]
        self.assertEqual(sum(p.endswith(".py") for p in protected),149)
        self.assertEqual(sum(p.endswith(".kt") for p in protected),78)
        self.assertEqual(sum(p.endswith(".sql") for p in protected),32)
        transition=json.loads((ROOT/"tests/ci_phase132_protected_transition.json").read_text())
        self.assertEqual(transition["format"], "altamam-ci-protected-transition-v1")
        self.assertEqual(transition["historical_source"], "de7dc1f3c775d4c0a0586a0c22b40538d4ed20c3")
        self.assertEqual(transition["candidate_source"], "18eff56ab739af427df8d6d9daf85ac75a7ca6b5")
        self.assertEqual(transition["historical_manifest_blob"], git_blob(historical))
        self.assertEqual(len(transition["changes"]), 44)
        effective=transition_inventory(protected, transition["changes"])
        # Owner-requested admin leave policy. Keep the historical 44-entry
        # transition intact; accept only these four reviewed exact blob changes.
        # In particular, unlinked ordinary admins are no longer valid actors.
        leave_policy_pins = {
            "tests/verify_prelink_user_requirements.py": ("1aa845064ed332a92cc34224cf59aaeb2c0d453a", "853bdf24a3757f49cd41afbd522b231500caa5ec"),
            "tests/verify_rbac_repository.kt": ("82b6d5b710361ba621f1ffbf8b383338d834876e", "dad723e3d43ed3da960e64aea31bba0a423ef790"),
            "tests/verify_section_c05_c08.py": ("cf5e1f4ad0ad23065cd17526dda0c154cc86522c", "b06555a77c8bdc69f573f5d9162621cfd8f4c2ae"),
            "tests/verify_rbac_05d.py": ("e8f9d71119819b292cf4ea16da3ac0a0afe9a224", "e6d72faef9f119e39136875017617c820bfdb10d"),
        }
        effective=transition_inventory(effective, {
            path: dict(previous=previous, current=current, scope="local-security-and-data-integrity-tests")
            for path, (previous, current) in leave_policy_pins.items()
        })
        # PR #132: permit only the reviewed isolated edit-client dependency
        # on the existing digest policy. Original isolation assertions remain,
        # with a new check that the edit client has no application callers.
        # Pin exact old/new blobs; do not relax the historical inventory.
        effective=transition_inventory(effective, {
            "tests/verify_attendance_sync_preflight.py": dict(
                previous="372ff4b01abbc0c739519ec48a60285205350bf7",
                current="a110a1bf8d1d79a538d05527f0c02d6400c9c943",
                scope="cloud-schema-and-gateway-contracts"),
        })
        # PR #133: allow only the reviewed security adapter to bind the isolated
        # edit client; all application callers remain prohibited.
        effective=transition_inventory(effective, {
            "tests/verify_attendance_sync_preflight.py": dict(
                previous="a110a1bf8d1d79a538d05527f0c02d6400c9c943",
                current="29d46d9edb688d5d4dbfb2a91ea3afad09679e33",
                scope="cloud-schema-and-gateway-contracts"),
        })
        self.assertEqual(set(effective), set(protected))
        changed=[p for p,sha in effective.items() if not (ROOT/p).is_file()
                 or (ROOT/p).is_symlink() or git_blob((ROOT/p).read_bytes())!=sha]
        self.assertEqual(changed,[])
        self.assertNotEqual(git_blob(b"fixture"),git_blob(b"changed"))
        self.assertEqual(partition(GROUPS),16)

    def test_transition_rejects_unlisted_invalid_and_rebased_entries(self):
        old = "a"*40
        new = "b"*40
        entry = dict(previous=old,current=new,scope="ci-and-acceptance-integration")
        base = {"tests/a.py":old,"tests/b.py":"c"*40}
        self.assertEqual(transition_inventory(base,{"tests/a.py":entry}),
                         {"tests/a.py":new,"tests/b.py":"c"*40})
        for changes in ({"tests/unknown.py":entry},
                        {"tests/a.py":dict(entry,previous=new)},
                        {"tests/a.py":dict(entry,current=old)},
                        {"tests/a.py":dict(entry,current="invalid")},
                        {"tests/a.py":dict(entry,current="e69de29bb2d1d6434b8b29ae775ad8c2e48c5391")},
                        {"tests/a.py":dict(entry,scope="unreviewed")}):
            with self.subTest(changes=changes), self.assertRaises(ValueError):
                transition_inventory(base,changes)

    def test_historical_evidence_is_not_controlled_benchmark(self):
        data=json.loads((ROOT/"tests/ci_final_observed_runs.json").read_text())
        self.assertEqual(len(data["runs"]),10)
        self.assertEqual(len({r["run"] for r in data["runs"]}),10)
        for r in data["runs"]:
            start=datetime.fromisoformat(r["run_started_at"])
            end=datetime.fromisoformat(r["last_job_completed_at"])
            self.assertEqual((end-start).total_seconds(),r["elapsed_seconds"])
            self.assertEqual(r["conclusion"],"success")
            self.assertEqual(r["jobs_success"],7)
        self.assertIn("not a controlled comparison",data["scope"])
        self.assertEqual(data["baseline_coverage"]["python_each"],907)
        self.assertEqual(data["latest_coverage"]["python_each"],927)

    def test_observation_rejects_invalid_resources_and_repeated_run(self):
        rows=[dict(source="a"*40,run=str(i),attempt="1",event="push",role=role,exit_code=0,
                   image="fixture",os="Linux",arch="X64",logical_cpus=4,
                   runner_memory_total_kib=16078392 if i==1 else 16367500,
                   sample_count=2,runner_cpu_busy_pct=50,elapsed_seconds=i)
              for i in (1,2,3) for role in ROLES]
        self.assertEqual(summarize(rows)["runs"],3)
        for key,val in (("runner_cpu_busy_pct",float("nan")),("runner_cpu_busy_pct",101),
                        ("runner_memory_total_kib",100),("logical_cpus",0),("exit_code",1),
                        ("elapsed_seconds",float("inf"))):
            with self.subTest(key=key),self.assertRaises(ValueError):
                summarize([dict(rows[0],**{key:val})]+rows[1:])
        repeated=[dict(r,run="1",attempt=r["run"]) for r in rows]
        with self.assertRaises(ValueError):
            summarize(repeated)

    def test_low_resources_do_not_select_tuned_profile(self):
        source=(ROOT/"tests/run_android_build_checks.sh").read_text()
        helper=source.split("ci_gradle_profile() {",1)[1].split("\n}",1)[0]
        for cpu,ram in (("1","16777216"),("4","1"),("unknown","16777216"),("4","unknown")):
            p=subprocess.run(["bash","-c","ci_gradle_profile() {"+helper+
                              '\n}\nci_gradle_profile "$1" "$2"',"fixture",cpu,ram],
                             capture_output=True,text=True,check=True,timeout=5)
            self.assertEqual(p.stdout.strip(),"baseline")
        self.assertIn("--no-build-cache",source)
        self.assertIn("--configuration-cache-problems=fail",source)
