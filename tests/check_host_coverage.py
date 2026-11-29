"""Reject missing, extra or repeated Kotlin host suites."""
from collections import Counter
from pathlib import Path
import sys


def verify(expected, completed):
    expected = set(expected)
    counts = Counter(completed)
    missing = sorted(expected - counts.keys())
    extra = sorted(counts.keys() - expected)
    repeated = sorted(name for name, count in counts.items() if count != 1)
    if missing or extra or repeated:
        raise ValueError(f"Host suite coverage failed: missing={missing}; extra={extra}; repeated={repeated}")
    return len(expected)


if __name__ == '__main__':
    root = Path(__file__).resolve().parent
    try:
        n = verify((p.stem for p in root.glob('verify_*.kt')), Path(sys.argv[1]).read_text().splitlines())
    except (ValueError, OSError, IndexError) as error:
        sys.exit(str(error))
    print(f'Host Kotlin suite coverage: {n}/{n} unique suites completed')
