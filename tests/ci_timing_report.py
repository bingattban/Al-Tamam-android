"""Record successful-run metrics; compare repeated measurements without using cached test results."""
import json
import os
from pathlib import Path
import re
import statistics
import sys

TIMING = re.compile(r"^CI_TIMING ([\w.-]+) ([0-9]+(?:\.[0-9]+)?) seconds\s*$")
REQUIRED = ("android-sdk-install", "android-build", "gradle-lint", "gradle-assemble",
            "emulator-boot", "instrumentation", "android-total")

def collect(log, env):
    timings = {}
    for line in log.splitlines():
        match = TIMING.fullmatch(line)
        if match:
            name, value = match.groups()
            timings.setdefault(name, []).append(float(value))
    missing = [name for name in REQUIRED if len(timings.get(name, [])) != 1]
    if missing:
        raise ValueError(f"missing or repeated required timing: {missing}")
    profile = re.findall(r"CI_GRADLE_RESOURCES cpu=([0-9]+) available_kib=([0-9]+) profile=(tuned|baseline|balanced)", log)
    experiment = re.findall(r"^CI_GRADLE_EXPERIMENT configuration_cache=(true|false) offline_after_reports=(true|false)$", log, re.M)
    if len(experiment) > 1:
        raise ValueError("repeated Gradle experiment marker")
    return {
        "configuration_cache_mode": experiment[0][0] if experiment else "false",
        "offline_after_reports": experiment[0][1] if experiment else "false",
        "source": env.get("GITHUB_SHA", ""),
        "run": env.get("GITHUB_RUN_ID", ""),
        "attempt": env.get("GITHUB_RUN_ATTEMPT", ""),
        "runner_os": env.get("RUNNER_OS", ""),
        "runner_arch": env.get("RUNNER_ARCH", ""),
        "image": env.get("ImageVersion", "unknown"),
        "execution_mode": env.get("CI_TIMING_EXECUTION_MODE", "combined"),
        "dependency_report_mode": next((line.split(": ", 1)[1] for line in log.splitlines()
                                        if line.startswith("CI_DEPENDENCY_REPORT_MODE: ")), "separate"),
        "requested_profile": env.get("CI_GRADLE_PROFILE", "auto"),
        "actual_profile": profile[-1][2] if profile else "baseline",
        "logical_cpus": int(profile[-1][0]) if profile else None,
        "cold_gradle": env.get("CI_COLD_GRADLE", "false"),
        "cold_sdk": env.get("CI_COLD_SDK", "false"),
        "sdk_cache_hit": env.get("CI_SDK_CACHE_HIT", ""),
        "sdk_package_origin": env.get("CI_SDK_PACKAGE_ORIGIN", "unrecorded"),
        "sdk_versions": [line for line in log.splitlines() if line.startswith("CI_SDK_VERSION ")],
        "timings_seconds": timings,
    }

def compare(records):
    if len(records) < 3:
        raise ValueError("at least three independent successful runs required")
    fields = ("source", "execution_mode", "dependency_report_mode", "runner_os", "runner_arch", "image", "requested_profile",
              "actual_profile", "logical_cpus", "configuration_cache_mode", "offline_after_reports", "cold_gradle", "cold_sdk", "sdk_cache_hit", "sdk_package_origin", "sdk_versions")
    reference = records[0]
    if not re.fullmatch(r"[0-9a-f]{40}", reference["source"]) or reference["image"] == "unknown":
        raise ValueError("source or runner image missing")
    identities = {(record["run"], record["attempt"]) for record in records}
    if (len(identities) != len(records) or len({run for run, _ in identities}) != len(records)
            or any(not run.isdecimal() or not attempt.isdecimal() for run, attempt in identities)):
        raise ValueError("duplicate or missing run identity")
    if any(any(record[key] != reference[key] for key in fields) for record in records[1:]):
        raise ValueError("incomparable source, image, profile, cache mode or SDK revisions")
    totals = [r["timings_seconds"]["android-total"][0] for r in records]
    return {"runs": len(records), "median_seconds": statistics.median(totals),
            "minimum_seconds": min(totals), "maximum_seconds": max(totals)}

def main():
    if len(sys.argv) > 1 and sys.argv[1] == "compare":
        records = [json.loads(Path(p).read_text(encoding="utf-8")) for p in sys.argv[2:]]
        print(json.dumps(compare(records), sort_keys=True))
        return
    report = collect(Path(sys.argv[1]).read_text(encoding="utf-8"), os.environ)
    print("CI_TIMING_JSON " + json.dumps(report, sort_keys=True))
    summary = os.environ.get("GITHUB_STEP_SUMMARY")
    if summary:
        with open(summary, "a", encoding="utf-8") as out:
            out.write("## Android acceptance timing\n\n")
            if report["execution_mode"] == "prebuilt-device":
                out.write("android-total is the full reference device job script only; build timings are from the shared build job. Compare wall time separately.\n\n")
            out.write("| Stage | Seconds |\n|---|---:|\n")
            for name, values in report["timings_seconds"].items():
                out.write(f"| {name} | {sum(values):.3f} |\n")
            out.write("\n```json\n" + json.dumps(report, indent=2, sort_keys=True) + "\n```\n")
if __name__ == "__main__":
    try:
        main()
    except (OSError, ValueError, KeyError, IndexError, TypeError) as error:
        sys.exit(f"FAIL: timing report: {error}")
