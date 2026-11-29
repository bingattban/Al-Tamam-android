"""Verify build identity and current-attempt device evidence. No cached result is trusted."""
import hashlib
import json
import os
from pathlib import Path
import re
import sys
from ci_device_partitions import MANIFEST, partition
from verify_device_completion import validate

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

def aggregate(root, results, env=os.environ):
    pair = verify_pair(root, env)
    partition(GROUPS)
    names = {f"altamam-shard-{pair['attempt']}-{name}" for name in GROUPS}
    if {p.name for p in results.iterdir()} != names:
        raise ValueError("missing, extra or stale partition artifact")
    total = 0
    for name in GROUPS:
        folder = results/f"altamam-shard-{pair['attempt']}-{name}"
        log = folder/"instrumentation.log"
        data = read_log(log)
        count = shard_log(data.decode("utf-8"), name)
        payload = dict(pair, partition=name, count=count, log_sha256=hashlib.sha256(data).hexdigest())
        if json.loads((folder/"evidence.json").read_text(encoding="utf-8")) != payload:
            raise ValueError("partition evidence identity mismatch")
        total += count
    if total != partition(GROUPS):
        raise ValueError("incomplete device coverage")
    return total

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
            print(f"PASS: independent device coverage {aggregate(Path(args[0]), Path(args[1]))}/15")
        else:
            raise ValueError("invalid arguments")
    except (OSError, ValueError, KeyError, TypeError, IndexError) as error:
        sys.exit(f"FAIL: parallel evidence: {error}")
