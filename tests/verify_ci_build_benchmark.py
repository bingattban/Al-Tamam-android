"""Ensure the benchmark is diagnostic and rejects incomplete samples."""
import json
from pathlib import Path
import unittest
from ci_build_benchmark import collect, REQUIRED

ROOT=Path(__file__).resolve().parents[1]

class BuildBenchmark(unittest.TestCase):
    def fixture(self, profile="auto"):
        env=dict(CI_GRADLE_PROFILE=profile,CI_BENCHMARK_SAMPLE="1",GITHUB_SHA="a"*40,
                 GITHUB_RUN_ID="123",GITHUB_RUN_ATTEMPT="1")
        row=dict(role="build",exit_code=0,source=env["GITHUB_SHA"],run="123",attempt="1",
                 image="fixture",sample_count=10)
        lines=[f"CI_TIMING {name} 10.0 seconds" for name in sorted(REQUIRED)]
        lines.extend(["CI_GRADLE_EXPERIMENT configuration_cache=false offline_after_reports=false",
                      "CI_DEPENDENCY_REPORT_MODE: batch",
                      "CI_GRADLE_RESOURCES cpu=4 available_kib=15000000 profile="+("tuned" if profile=="auto" else "balanced") if profile in ("auto","balanced") else "CI_GRADLE_PROFILE: baseline",
                      "CI_SDK_VERSION platforms/android-36 Pkg.Revision=2",
                      "CI_SDK_VERSION build-tools/36.0.0 Pkg.Revision=36.0.0",
                      "CI_SDK_VERSION platform-tools Pkg.Revision=37.0.3",
                      "CI_OBSERVATION_JSON "+json.dumps(row)])
        return "\n".join(lines),env

    def test_both_profiles_and_fail_closed(self):
        for profile in ("auto","baseline","balanced"):
            log,env=self.fixture(profile)
            self.assertEqual(collect(log,env)["profile"],profile)
            for bad in (log+"\nCI_RECOVERY: retry",log.replace("CI_TIMING gradle-lint","missing"),
                        log.replace("CI_DEPENDENCY_REPORT_MODE: batch","CI_DEPENDENCY_REPORT_MODE: separate"),
                        log.replace('"exit_code": 0','"exit_code": 7'),
                        log.replace('"source": "'+"a"*40+'"','"source": "'+"b"*40+'"')):
                with self.assertRaises(ValueError):
                    collect(bad,env)
        log,env=self.fixture()
        with self.assertRaises(ValueError):
            collect(log.replace("profile=tuned","profile=baseline"),env)

    def test_benchmark_isolated_from_publication(self):
        w=(ROOT/".github/workflows/gradle-build-benchmark.yml").read_text()
        self.assertIn("branches: [ci-build-benchmark-balanced-129]",w)
        self.assertIn("profile: [auto, baseline]",w)
        self.assertIn("sample: [1, 2, 3]",w)
        self.assertIn("cache-read-only: true",w)
        self.assertIn("bash tests/build_ci_apk_pair.sh",w)
        self.assertIn("persist-credentials: false",w)
        self.assertNotIn("upload-artifact",w)
        self.assertNotIn("continue-on-error",w)
        self.assertNotIn("pull_request_target",w)
        self.assertNotIn("secrets.",w)
        self.assertNotIn("actions: write",w)
        original=(ROOT/".github/workflows/android-acceptance.yml").read_text()
        self.assertIn("wait_ci_gates.py --parallel",original)
        self.assertIn("sha256sum -c SHA256SUMS.txt",original)
