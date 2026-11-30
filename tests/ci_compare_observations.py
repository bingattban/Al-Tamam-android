"""Compare complete observations of repeated same-source runs, not acceptance evidence."""
import json
import math
from pathlib import Path
import re
import statistics
import sys
from ci_observe import ROLES

def summarize(records):
    groups = {}
    for row in records:
        key = (row["source"],row["run"],row["attempt"],row["event"])
        if not re.fullmatch(r"[0-9a-f]{40}",key[0]) or not all(x.isdecimal() for x in key[1:3]):
            raise ValueError("invalid run identity")
        group = groups.setdefault(key,{})
        if row["role"] in group or row["role"] not in ROLES or row["exit_code"] != 0:
            raise ValueError("duplicate, unknown or failed observation")
        if row["image"] in ("","unknown") or row["sample_count"] < 2 or row["runner_cpu_busy_pct"] is None:
            raise ValueError("incomplete telemetry")
        cpu, memory, cpus = row["runner_cpu_busy_pct"], row["runner_memory_total_kib"], row["logical_cpus"]
        if (not isinstance(cpu, (int,float)) or not math.isfinite(cpu) or not 0 <= cpu <= 100
                or type(memory) is not int or memory <= 0 or type(cpus) is not int or cpus <= 0):
            raise ValueError("invalid resource observation")
        if not isinstance(row["elapsed_seconds"],(int,float)) or not 0 <= row["elapsed_seconds"] < 86400:
            raise ValueError("invalid duration")
        group[row["role"]] = row
    if len(groups)<3 or len({k[1] for k in groups})!=len(groups):
        raise ValueError("three independent runs required")
    if len({(k[0],k[3]) for k in groups})!=1:
        raise ValueError("compare same source and event")
    source,_,_,event=next(iter(groups))
    if event not in ("push","pull_request","workflow_dispatch"):
        raise ValueError("unknown event")
    roles=set(ROLES)-({"device-full"} if event=="pull_request" else set())
    if any(set(g)!=roles for g in groups.values()):
        raise ValueError("incomplete role coverage")
    reference=next(iter(groups.values()))
    for group in groups.values():
        for role in roles:
            if any(group[role][key]!=reference[role][key] for key in
                   ("image","os","arch","logical_cpus")):
                raise ValueError("runner characteristics differ")
    # Hosted runners of the same class have small reserved-memory differences.
    # Compare the entire per-role range, not only each sample versus a reference.
    for role in roles:
        memory = [g[role]["runner_memory_total_kib"] for g in groups.values()]
        if max(memory) - min(memory) > min(memory) * 0.02:
            raise ValueError("runner memory capacities differ by more than 2 percent")
    return dict(source=source,event=event,runs=len(groups),
                median_role_seconds={role:statistics.median(g[role]["elapsed_seconds"] for g in groups.values())
                                     for role in sorted(roles)},
                scope="command elapsed only; independently verify successful workflow and matching SDK/cache/Gradle conditions")

if __name__=="__main__":
    try:
        marker="CI_OBSERVATION_JSON "
        rows=[json.loads(line.split(marker,1)[1]) for name in sys.argv[1:]
              for line in Path(name).read_text(encoding="utf-8").splitlines()
              if marker in line and line.split(marker,1)[1].startswith("{")]
        print(json.dumps(summarize(rows),sort_keys=True))
    except (OSError,ValueError,KeyError,TypeError,AttributeError) as error:
        sys.exit("Invalid comparison: "+str(error))
