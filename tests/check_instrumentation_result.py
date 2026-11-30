"""Validate the complete raw Android instrumentation result, not just the final exit code."""
from pathlib import Path
import re
import sys

STAGES = (
    "fresh-database",
    "upgrade",
    "reminder-migration",
    "corruption-preservation",
    "repository-foundation",
    "repository-attendance",
    "mandatory-attendance",
    "mandatory-second",
    "membership",
    "quick-attendance",
    "prelink",
    "arabic-pdf",
    "backup-durability",
    "excel-xml",
    "sync-keystore",
    "migration-approval-keystore",
)


def accepted(output: str) -> bool:
    lines = output.splitlines()
    if any(re.search(r"FAIL:|INSTRUMENTATION_FAILED|INSTRUMENTATION_ABORTED", line) for line in lines):
        return False
    starts = [line.split("=", 1)[1].strip() for line in lines
              if line.startswith("INSTRUMENTATION_STATUS: altamam_stage=")]
    completed = [line.removeprefix("PASS_STAGE: ").strip() for line in lines
                 if line.startswith("PASS_STAGE: ")]
    codes = [line.strip() for line in lines if line.startswith("INSTRUMENTATION_CODE:")]
    summaries = [line for line in lines if line.startswith("PASS: fresh V8, corruption preservation")]
    # Require all named real stages, in order and exactly once, followed by one successful terminal code.
    return (starts == list(STAGES) and completed == list(STAGES)
            and codes == ["INSTRUMENTATION_CODE: -1"] and len(summaries) == 1
            and lines.index(summaries[0]) < next(i for i, line in enumerate(lines) if line.startswith("INSTRUMENTATION_CODE:"))
            and max(i for i, line in enumerate(lines) if line.startswith("PASS_STAGE: ")) < lines.index(summaries[0])
            and max(i for i, line in enumerate(lines) if line.startswith("INSTRUMENTATION_STATUS: altamam_stage=")) < min(i for i, line in enumerate(lines) if line.startswith("PASS_STAGE: ")))


if __name__ == "__main__":
    if len(sys.argv) != 2 or not accepted(Path(sys.argv[1]).read_text(encoding="utf-8")):
        print("FAIL: incomplete or unsuccessful Android instrumentation evidence", file=sys.stderr)
        sys.exit(1)
    print(f"PASS: all {len(STAGES)} instrumentation stages verified")
