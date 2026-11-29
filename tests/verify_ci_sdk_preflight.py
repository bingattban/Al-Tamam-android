"""Regression coverage for exact preinstalled emulator fast path."""
import os
from pathlib import Path
import subprocess
import tempfile
import unittest
from ci_timing_report import collect, compare, REQUIRED

ROOT=Path(__file__).resolve().parents[1]

class SdkCachePreflight(unittest.TestCase):
    def test_exact_match_only_and_no_mutation(self):
        with tempfile.TemporaryDirectory() as tmp:
            sdk=Path(tmp)
            em=sdk/"emulator"
            image=sdk/"system-images/android-35/google_apis/x86_64"
            for p in (em/"qemu/linux-x86_64",image):
                p.mkdir(parents=True)
            props=em/"source.properties"
            props.write_text("Pkg.Revision=37.3.10\n")
            image_props=image/"source.properties"
            content="Pkg.Revision=9\nAndroidVersion.ApiLevel=35\nSystemImage.Abi=x86_64\nSystemImage.TagId=google_apis\n"
            image_props.write_text(content)
            for p in (em/"emulator",em/"qemu/linux-x86_64/qemu-system-x86_64",
                      image/"system.img",image/"vendor.img",image/"ramdisk.img",image/"kernel-ranchu"):
                p.write_text("fixture");p.chmod(0o755)
            env=dict(os.environ,ANDROID_HOME=str(sdk),CI="true",GITHUB_ACTIONS="true",ImageVersion="20261122.23.1")
            def probe(**override):
                return subprocess.run(["bash",str(ROOT/"tests/ci_sdk_cache_preflight.sh")],
                                      env=dict(env,**override),capture_output=True,text=True,timeout=5,check=True).stdout.strip()
            before={p.relative_to(sdk):p.read_bytes() for p in sdk.rglob("*") if p.is_file()}
            self.assertEqual(probe(),"preinstalled=true")
            self.assertEqual(before,{p.relative_to(sdk):p.read_bytes() for p in sdk.rglob("*") if p.is_file()})
            self.assertEqual(probe(ImageVersion="other"),"preinstalled=false")
            props.write_text("Pkg.Revision=37.3.11\n")
            self.assertEqual(probe(),"preinstalled=false")
            props.write_text("Pkg.Revision=37.3.10\n")
            for changed in (content.replace("Pkg.Revision=9","Pkg.Revision=10"),
                            content.replace("google_apis","google_apis_playstore"),
                            content.replace("x86_64","arm64-v8a")):
                image_props.write_text(changed)
                self.assertEqual(probe(),"preinstalled=false")
            image_props.write_text(content)
            (image/"vendor.img").unlink()
            self.assertEqual(probe(),"preinstalled=false")

    def test_workflow_cache_override_and_original_gates(self):
        workflow=(ROOT/".github/workflows/android-acceptance.yml").read_text()
        self.assertEqual(workflow.count('bash tests/ci_sdk_cache_preflight.sh >> "$GITHUB_OUTPUT"'),2)
        self.assertEqual(workflow.count("steps.sdk-scope.outputs.preinstalled != 'true' || inputs.prefer_cached_sdk == true"),2)
        self.assertIn("inputs.cold_sdk != true",workflow)
        self.assertIn("CI_SDK_PACKAGE_ORIGIN:",workflow)
        self.assertIn("wait_ci_gates.py --parallel",workflow)
        self.assertIn("sha256sum -c SHA256SUMS.txt",workflow)
        runner=(ROOT/"tests/run_android_ci.sh").read_text()
        self.assertIn("time bash tests/prepare_android_sdk.sh",runner)
        self.assertIn("-no-snapshot",runner)

    def test_comparison_requires_distinct_runs_and_package_origin(self):
        log="\n".join(f"CI_TIMING {name} 10 seconds" for name in REQUIRED)
        env=dict(GITHUB_SHA="a"*40,GITHUB_RUN_ATTEMPT="1",ImageVersion="fixture",
                 RUNNER_OS="Linux",RUNNER_ARCH="X64",CI_SDK_PACKAGE_ORIGIN="preinstalled-verified")
        rows=[collect(log,dict(env,GITHUB_RUN_ID=str(i))) for i in (1,2,3)]
        self.assertEqual(compare(rows)["median_seconds"],10)
        with self.assertRaises(ValueError):
            compare(rows[:2]+[dict(rows[2],sdk_package_origin="cache-restored")])
        with self.assertRaises(ValueError):
            compare([dict(r,run="1",attempt=str(i)) for i,r in enumerate(rows,1)])
