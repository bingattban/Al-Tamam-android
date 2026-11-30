"""Read-only runner telemetry; execute the original command once, preserve exit status."""
import json
import os
from pathlib import Path
import subprocess
import sys
import time

ROLES = ("core", "cloud", "build", "device-attendance", "device-repository",
         "device-foundation", "device-full")

def sample():
    cpu = [int(x) for x in Path("/proc/stat").read_text().splitlines()[0].split()[1:9]]
    mem = {line.split(":")[0]: int(line.split()[1])
           for line in Path("/proc/meminfo").read_text().splitlines()
           if line.startswith(("MemTotal:", "MemAvailable:"))}
    return sum(cpu), cpu[3]+cpu[4], mem["MemTotal"], mem["MemAvailable"]

def utilization(first, last):
    total, idle = last[0]-first[0], last[1]-first[1]
    return round(100*(total-idle)/total, 2) if total > 0 and 0 <= idle <= total else None

def observe(role, command):
    if role not in ROLES or not command:
        raise ValueError("invalid role or missing command")
    env = dict(os.environ, ALTAMAM_CI_CASE_TIMING="1")
    samples = []
    start = time.monotonic()
    def take():
        try:
            samples.append(sample())
        except (OSError, ValueError, KeyError, IndexError):
            pass
    take()
    proc = subprocess.Popen(command, env=env)
    while True:
        try:
            rc = proc.wait(timeout=1)
            break
        except subprocess.TimeoutExpired:
            take()
    take()
    report = dict(role=role, source=env.get("GITHUB_SHA",""), run=env.get("GITHUB_RUN_ID",""),
                  attempt=env.get("GITHUB_RUN_ATTEMPT",""), event=env.get("GITHUB_EVENT_NAME",""),
                  image=env.get("ImageVersion","unknown"), os=env.get("RUNNER_OS",""),
                  arch=env.get("RUNNER_ARCH",""), logical_cpus=os.cpu_count(),
                  elapsed_seconds=round(time.monotonic()-start,3), exit_code=rc,
                  sample_count=len(samples),
                  runner_cpu_busy_pct=utilization(samples[0],samples[-1]) if len(samples)>=2 else None,
                  runner_memory_total_kib=samples[0][2] if samples else None,
                  runner_min_available_kib=min((x[3] for x in samples),default=None))
    print("CI_OBSERVATION_JSON "+json.dumps(report,sort_keys=True),flush=True)
    if env.get("GITHUB_STEP_SUMMARY"):
        try:
            with open(env["GITHUB_STEP_SUMMARY"],"a",encoding="utf-8") as out:
                out.write("\n## Runner-wide resource observation (diagnostic only)\n\n~~~json\n"+
                          json.dumps(report,indent=2,sort_keys=True)+"\n~~~\n")
        except OSError:
            print("CI observation summary unavailable",file=sys.stderr)
    return rc if rc >= 0 else 128-rc

if __name__ == "__main__":
    try:
        sys.exit(observe(sys.argv[1],sys.argv[2:]))
    except (OSError,ValueError,IndexError) as error:
        sys.exit("CI observation could not start: "+str(error))
