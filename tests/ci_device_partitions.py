"""Candidate device partitions: no partial acceptance mode in this phase."""
import json
from pathlib import Path
import sys
from verify_device_completion import EXPECTED, validate

MANIFEST = Path(__file__).with_name("ci_device_partitions.json")

def partition(groups):
    if set(groups) != {"attendance", "repository", "foundation"}:
        raise ValueError("unexpected partition names")
    merged = [name for group in groups.values() for name in group]
    if len(merged) != len(EXPECTED) or set(merged) != set(EXPECTED):
        raise ValueError("partition must cover each original check exactly once")
    for group in groups.values():
        if not group or group != sorted(group, key=EXPECTED.index):
            raise ValueError("partition order differs from original")
    if groups["attendance"] != ["RepositoryAttendanceChecks"]:
        raise ValueError("dependent attendance scenario must remain intact")
    return len(merged)

def verify(log, groups):
    # Full device log remains mandatory: no individual shard may grant acceptance.
    validate(log)
    return partition(groups)

if __name__ == "__main__":
    try:
        manifest = json.loads(MANIFEST.read_text(encoding="utf-8"))
        count = verify(Path(sys.argv[1]).read_text(encoding="utf-8"), manifest["groups"])
    except (OSError, ValueError, KeyError, IndexError, TypeError) as error:
        sys.exit(f"FAIL: {error}")
    print(f"PASS: candidate partition inventory {count}/{count}; full run required")
