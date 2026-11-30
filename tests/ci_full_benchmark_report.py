"""Report recorded full acceptance measurements, not authorization to publish."""
from datetime import datetime
import json
import math
from pathlib import Path
import re
import statistics
import sys

ROLES=("core","cloud","build","device-attendance","device-repository","device-foundation","device-full")
COVERAGE=dict(python_host=941,python_cloud=941,kotlin=78,device=15,sql_schema=11,sql_fixtures=11,gateway_pass=True)
CONDITIONS=("runner","profile","requested_profile","configuration_cache","offline_after_reports",
            "dependency_report_mode","sdk_cache_hit","shared_dependency_cache_hit","wrapper_cache_hit","sdk_versions")

def delta(start,end):
    value=(datetime.fromisoformat(end)-datetime.fromisoformat(start)).total_seconds()
    if value<0:
        raise ValueError("reversed timestamps")
    return value

def report(data):
    runs=data["runs"]
    source=data["source"]
    if len(runs)!=3 or len({r["run"] for r in runs})!=3 or not re.fullmatch(r"[0-9a-f]{40}",source):
        raise ValueError("three distinct same-source runs required")
    seen=set()
    commands={role:[] for role in ROLES}
    memory={role:[] for role in ROLES}
    for r in runs:
        if (r["source"]!=source or r["event"]!="push" or r["attempt"]!=1
                or r["conclusion"]!="success" or r["tested_apk"] is not True
                or not re.fullmatch(r"[0-9a-f]{64}",r["apk_sha256"])):
            raise ValueError("invalid run evidence")
        if r["coverage"]!=COVERAGE:
            raise ValueError("coverage mismatch")
        if any(r[k]!=runs[0][k] for k in CONDITIONS):
            raise ValueError("different run conditions")
        if (r["runner"]["logical_cpus"]!=4 or r["profile"]!="tuned"
                or r["requested_profile"]!="auto" or r["configuration_cache"] is not False
                or r["offline_after_reports"] is not False or r["dependency_report_mode"]!="batch"
                or any(r[k] is not True for k in ("sdk_cache_hit","shared_dependency_cache_hit","wrapper_cache_hit"))):
            raise ValueError("unexpected benchmark conditions")
        jobs={j["role"]:j for j in r["jobs"]}
        if len(r["jobs"])!=7 or set(jobs)!=set(ROLES):
            raise ValueError("missing or repeated job")
        for role,j in jobs.items():
            if j["job"] in seen or j["conclusion"]!="success":
                raise ValueError("duplicate or failed job")
            seen.add(j["job"])
            delta(r["started_at"],j["started_at"])
            duration=delta(j["started_at"],j["completed_at"])
            delta(j["completed_at"],r["completed_at"])
            command=j["command_seconds"]
            if not isinstance(command,(int,float)) or not math.isfinite(command) or not 0<command<=duration:
                raise ValueError("invalid command duration")
            if type(j["runner_memory_kib"]) is not int or j["runner_memory_kib"]<=0:
                raise ValueError("invalid memory")
            commands[role].append(command)
            memory[role].append(j["runner_memory_kib"])
        build=jobs["build"]
        full=jobs["device-full"]
        if max(datetime.fromisoformat(j["completed_at"]) for j in jobs.values())!=datetime.fromisoformat(r["completed_at"]):
            raise ValueError("last completion mismatch")
        gaps=[delta(build["completed_at"],j["started_at"]) for role,j in jobs.items() if role.startswith("device-")]
        if (r["elapsed_seconds"]!=delta(r["started_at"],r["completed_at"])
                or r["full_start_after_build_seconds"]!=delta(build["completed_at"],full["started_at"])
                or r["max_device_start_after_build_seconds"]!=max(gaps)):
            raise ValueError("timestamp-derived metric mismatch")
        for value in r["timings_seconds"].values():
            if not isinstance(value,(int,float)) or not math.isfinite(value) or not 0<=value<3600:
                raise ValueError("invalid stage duration")
    if any(max(v)-min(v)>min(v)*0.02 for v in memory.values()):
        raise ValueError("runner memory capacity differs")
    return dict(runs=len(runs),wall_seconds=statistics.median(r["elapsed_seconds"] for r in runs),
                full_start_after_build_seconds=statistics.median(r["full_start_after_build_seconds"] for r in runs),
                max_device_start_after_build_seconds=statistics.median(r["max_device_start_after_build_seconds"] for r in runs),
                build_seconds=statistics.median(r["timings_seconds"]["build"] for r in runs),
                full_device_seconds=statistics.median(r["timings_seconds"]["full_device"] for r in runs),
                command_medians={k:statistics.median(v) for k,v in commands.items()},
                scope=data["scope"],decision=data["decision"])

if __name__=="__main__":
    try:
        print(json.dumps(report(json.loads(Path(sys.argv[1]).read_text(encoding="utf-8"))),sort_keys=True))
    except (ValueError,KeyError,TypeError,IndexError,OSError) as error:
        sys.exit("Invalid full benchmark evidence: "+str(error))
