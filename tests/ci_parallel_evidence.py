"""Verify build identity and current-attempt device evidence. No cached result is trusted."""
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import sys
from ci_device_partitions import MANIFEST, partition
from verify_device_completion import EXPECTED, MARKER, validate

GROUPS = json.loads(MANIFEST.read_text(encoding="utf-8"))["groups"]
FILES = ("app.apk", "test.apk", "build-timing.log")

def digest(path):
    if not path.is_file() or path.is_symlink() or not path.stat().st_size:
        raise ValueError(f"missing or invalid input: {path.name}")
    h = hashlib.sha256()
    with path.open("rb") as stream:
        for block in iter(lambda: stream.read(1024*1024), b""):
            h.update(block)
    return h.hexdigest()

def identity(env=os.environ):
    source = env["GITHUB_SHA"]
    run, attempt = env["GITHUB_RUN_ID"], env["GITHUB_RUN_ATTEMPT"]
    if not re.fullmatch(r"[0-9a-f]{40}", source) or not run.isdecimal() or not attempt.isdecimal():
        raise ValueError("invalid CI identity")
    return {"source": source, "run": run, "attempt": attempt}

def pair_record(root, env=os.environ):
    return dict(identity(env), sha256={name: digest(root/name) for name in FILES})

def verify_pair(root, env=os.environ):
    root = Path(root)
    expected = pair_record(root, env)
    if json.loads((root/"identity.json").read_text(encoding="utf-8")) != expected:
        raise ValueError("wrong source, run, attempt or APK pair digest")
    return expected

def shard_log(text, name):
    partition(GROUPS)
    if name not in GROUPS:
        raise ValueError("unknown partition")
    lines = text.splitlines()
    if lines.count(f"PASS: device partition {name}") != 1:
        raise ValueError("missing or duplicate partition success marker")
    if sum(bool(re.fullmatch(r"INSTRUMENTATION_CODE: -1\s*", x)) for x in lines) != 1:
        raise ValueError("instrumentation result not successful")
    if re.search(r"FAIL:|INSTRUMENTATION_FAILED|INSTRUMENTATION_ABORTED", text):
        raise ValueError("device failure marker")
    return validate(text, GROUPS[name])

def read_log(path):
    # Read one immutable byte snapshot for validation and its SHA-256.
    if not path.is_file() or path.is_symlink() or not 0 < path.stat().st_size <= 16*1024*1024:
        raise ValueError("invalid device log")
    with path.open("rb") as stream:
        data = stream.read(16*1024*1024+1)
    if not 0 < len(data) <= 16*1024*1024:
        raise ValueError("invalid device log length")
    return data

def record(root, name, log, out, env=os.environ):
    pair = verify_pair(root, env)
    data = read_log(log)
    count = shard_log(data.decode("utf-8"), name)
    out.mkdir()
    (out/"instrumentation.log").write_bytes(data)
    payload = dict(pair, partition=name, count=count, log_sha256=hashlib.sha256(data).hexdigest())
    (out/"evidence.json").write_text(json.dumps(payload, sort_keys=True)+"\n", encoding="utf-8")

def validated_evidence(root, results, env=os.environ):
    """Return verified, bounded log snapshots and pair identity within one command."""
    pair = verify_pair(root, env)
    partition(GROUPS)
    names = {f"altamam-shard-{pair['attempt']}-{name}" for name in GROUPS}
    if {p.name for p in results.iterdir()} != names:
        raise ValueError("missing, extra or stale partition artifact")
    total = 0
    logs = {}
    for name in GROUPS:
        folder = results/f"altamam-shard-{pair['attempt']}-{name}"
        log = folder/"instrumentation.log"
        data = read_log(log)
        count = shard_log(data.decode("utf-8"), name)
        payload = dict(pair, partition=name, count=count, log_sha256=hashlib.sha256(data).hexdigest())
        if json.loads((folder/"evidence.json").read_text(encoding="utf-8")) != payload:
            raise ValueError("partition evidence identity mismatch")
        total += count
        logs[name] = data
    if total != partition(GROUPS):
        raise ValueError("incomplete device coverage")
    return pair, total, logs

def aggregate(root, results, env=os.environ):
    return validated_evidence(root, results, env)[1]

def prepare_pr(root, results, out, env=os.environ):
    if env.get("GITHUB_EVENT_NAME") != "pull_request":
        raise ValueError("PR-only preparation is forbidden for main or manual acceptance")
    pair, total, _ = validated_evidence(root, results, env)
    if total != len(EXPECTED):
        raise ValueError("incomplete partition coverage")
    # A failed reference cannot be replaced using this function outside a PR.
    out.mkdir()
    name = "Al-Tamam-V8-acceptance-debug.apk"
    shutil.copyfile(root/"app.apk", out/name)
    if digest(out/name) != pair["sha256"]["app.apk"]:
        raise ValueError("final APK digest mismatch")
    (out/"SOURCE_COMMIT.txt").write_text(pair["source"]+"\n", encoding="utf-8")
    (out/"SHA256SUMS.txt").write_text(pair["sha256"]["app.apk"]+"  "+name+"\n", encoding="utf-8")
    return pair

def summarize(root, results, env=os.environ):
    pair, total, logs = validated_evidence(root, results, env)
    durations = {}
    group_durations = {}
    attendance_details = {}
    for name in GROUPS:
        log = logs[name].decode("utf-8")
        measured = {match.group(2): int(match.group(3)) for line in log.splitlines()
                    if (match := MARKER.fullmatch(line)) and match.group(1) == "PASS"}
        group_durations.update(measured)
        durations[name] = sum(measured.values())
        if name == "attendance":
            attendance_details = {match.group(1): int(match.group(2)) for line in log.splitlines()
                                  if (match := re.fullmatch(r"CI_ATTENDANCE_TIMING: ([a-z-]+) \(([0-9]+)ms\)\s*", line))}
    mode = "parallel-pr" if env.get("GITHUB_EVENT_NAME") == "pull_request" else "parallel-plus-full-reference"
    report = dict(pair, mode=mode, coverage=total, partition_check_ms=durations,
                  group_check_ms=group_durations, attendance_section_ms=attendance_details,
                  longest_partition_check_ms=max(durations.values()),
                  sum_partition_check_ms=sum(durations.values()))
    print("CI_PARALLEL_SUMMARY "+json.dumps(report, sort_keys=True))
    if env.get("GITHUB_STEP_SUMMARY"):
        with open(env["GITHUB_STEP_SUMMARY"], "a", encoding="utf-8") as out:
            out.write(f"\n## Device acceptance ({mode})\n\nCoverage: {total}/{len(EXPECTED)}\n\n")
            out.write("| Partition | Check time (seconds) |\n|---|---:|\n")
            for name, ms in durations.items():
                out.write(f"| {name} | {ms/1000:.3f} |\n")
            out.write("\n| Device group | Seconds |\n|---|---:|\n")
            for group, ms in sorted(group_durations.items(), key=lambda item: -item[1]):
                out.write(f"| {group} | {ms/1000:.3f} |\n")
            if attendance_details:
                out.write("\n| Attendance scenario section | Seconds |\n|---|---:|\n")
                for section, ms in sorted(attendance_details.items(), key=lambda item: -item[1]):
                    out.write(f"| {section} | {ms/1000:.3f} |\n")
            out.write("\nTimes exclude setup, queue, transfer and build; not total wall time.\n")
    return report

if __name__ == "__main__":
    try:
        mode, *args = sys.argv[1:]
        if mode == "create-pair" and len(args) == 1:
            root = Path(args[0])
            (root/"identity.json").write_text(json.dumps(pair_record(root), sort_keys=True)+"\n", encoding="utf-8")
        elif mode == "verify-pair" and len(args) == 1:
            verify_pair(Path(args[0]))
        elif mode == "record" and len(args) == 4:
            record(Path(args[0]), args[1], Path(args[2]), Path(args[3]))
        elif mode == "aggregate" and len(args) == 2:
            print(f"PASS: independent device coverage {aggregate(Path(args[0]), Path(args[1]))}/{len(EXPECTED)}")
        elif mode == "prepare-pr" and len(args) == 3:
            prepare_pr(Path(args[0]), Path(args[1]), Path(args[2]))
        elif mode == "summarize" and len(args) == 2:
            summarize(Path(args[0]), Path(args[1]))
        else:
            raise ValueError("invalid arguments")
    except (OSError, ValueError, KeyError, TypeError, IndexError) as error:
        sys.exit(f"FAIL: parallel evidence: {error}")
