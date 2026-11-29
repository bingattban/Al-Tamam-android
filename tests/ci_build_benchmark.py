"""Summarize one independent build sample, never substitute for device acceptance."""
import json
import math
import os
from pathlib import Path
import re
import sys

TIMING=re.compile(r"^CI_TIMING (android-build|gradle-toolchain|gradle-compile-dependencies|gradle-lint|gradle-assemble) ([0-9]+(?:\.[0-9]+)?) seconds\s*$", re.M)
REQUIRED={"android-build","gradle-toolchain","gradle-compile-dependencies","gradle-lint","gradle-assemble"}

def collect(text, env):
    profile=env["CI_GRADLE_PROFILE"]
    sample=env["CI_BENCHMARK_SAMPLE"]
    if profile not in ("auto","baseline","balanced") or sample not in ("1","2","3"):
        raise ValueError("invalid benchmark sample")
    if "CI_RECOVERY:" in text:
        raise ValueError("dependency recovery makes sample incomparable")
    if text.count("CI_GRADLE_EXPERIMENT configuration_cache=false offline_after_reports=false")!=1:
        raise ValueError("unexpected experimental mode")
    if text.count("CI_DEPENDENCY_REPORT_MODE: batch")!=1:
        raise ValueError("unexpected dependency report mode")
    matches=TIMING.findall(text)
    if len(matches)!=len(REQUIRED) or {name for name,_ in matches}!=REQUIRED:
        raise ValueError("missing or repeated build timings")
    timings={name:float(value) for name,value in matches}
    if any(not math.isfinite(value) or not 0<=value<3600 for value in timings.values()):
        raise ValueError("invalid build timing")
    rows=[json.loads(line[len("CI_OBSERVATION_JSON "):]) for line in text.splitlines()
          if line.startswith("CI_OBSERVATION_JSON ")]
    if len(rows)!=1:
        raise ValueError("missing or repeated observation")
    row=rows[0]
    if (row["role"]!="build" or row["exit_code"]!=0 or row["source"]!=env["GITHUB_SHA"]
        or row["run"]!=env["GITHUB_RUN_ID"] or row["attempt"]!=env["GITHUB_RUN_ATTEMPT"]
        or not re.fullmatch(r"[0-9a-f]{40}",row["source"])
        or row["image"] in ("","unknown") or row["sample_count"]<2):
        raise ValueError("invalid build observation")
    expected_profile={"auto":"tuned","balanced":"balanced","baseline":"baseline"}[profile]
    if profile in ("auto","balanced"):
        actual=re.findall(r"^CI_GRADLE_RESOURCES cpu=[0-9]+ available_kib=[0-9]+ profile=(tuned|baseline|balanced)$",text,re.M)
        if actual!=[expected_profile]:
            raise ValueError("sample did not select requested resource profile")
    elif text.count("CI_GRADLE_PROFILE: baseline")!=1:
        raise ValueError("baseline profile not observed")
    sdk=[line for line in text.splitlines() if line.startswith("CI_SDK_VERSION ")]
    if len(sdk)!=3 or any("Pkg.Revision=" not in line for line in sdk):
        raise ValueError("missing build SDK revisions")
    return dict(source=row["source"],run=row["run"],attempt=row["attempt"],sample=int(sample),
                profile=profile,actual_profile=expected_profile,
                runner=row,sdk_versions=sdk,timings_seconds=timings,
                scope="build-only; verify actual dependency cache condition in job log; not device acceptance")

def main():
    result=collect(Path(sys.argv[1]).read_text(encoding="utf-8"),os.environ)
    print("CI_BUILD_BENCHMARK "+json.dumps(result,sort_keys=True))
    if os.environ.get("GITHUB_STEP_SUMMARY"):
        with open(os.environ["GITHUB_STEP_SUMMARY"],"a",encoding="utf-8") as out:
            out.write("\n## Build-only benchmark sample\n\n~~~json\n"+json.dumps(result,indent=2,sort_keys=True)+"\n~~~\n")

if __name__=="__main__":
    try:
        main()
    except (OSError, ValueError, KeyError, TypeError, IndexError) as error:
        sys.exit("Invalid benchmark sample: "+str(error))
