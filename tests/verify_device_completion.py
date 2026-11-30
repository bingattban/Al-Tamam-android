"""Fail closed if any registered device group did not complete exactly once."""
from pathlib import Path
import re
import sys

EXPECTED = ["exerciseFreshDatabase","exerciseUpgrade","ReminderMigrationChecks","exerciseCorruptionPreservation","RepositoryFoundationChecks","RepositoryAttendanceChecks","MandatoryAttendanceChecks","MandatorySecondChecks","MembershipInstrumentationChecks","QuickAttendanceInstrumentationChecks","PreLinkRequirementsChecks","exerciseArabicPdf","exerciseBackupDirectoryDurability","exerciseExcelXmlSecurity","exerciseSyncKeyStore","MigrationApprovalKeyChecks"]
MARKER = re.compile(r"^CI_CHECK_(START|PASS): ([A-Za-z][A-Za-z0-9_]*)(?: \(([0-9]+)ms\))?\s*$")

def validate(log, expected=EXPECTED):
    actual = []
    for line in log.splitlines():
        if not line.startswith("CI_CHECK_"):
            continue
        match = MARKER.fullmatch(line)
        if match is None:
            raise ValueError("malformed device checkpoint")
        kind, name, elapsed = match.groups()
        if (kind == "PASS") != (elapsed is not None):
            raise ValueError("invalid checkpoint timing")
        actual.append((kind, name))
    required = [(kind, name) for name in expected for kind in ("START", "PASS")]
    if actual != required:
        raise ValueError("device checkpoint sequence incomplete, repeated or out of order")
    return len(expected)

if __name__ == "__main__":
    try:
        count = validate(Path(sys.argv[1]).read_text(encoding="utf-8"))
    except (OSError, ValueError, IndexError) as error:
        sys.exit(f"FAIL: {error}")
    print(f"PASS: device checkpoint coverage {count}/{count}")
