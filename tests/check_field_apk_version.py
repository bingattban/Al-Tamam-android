"""Verify version and package from the actual accepted APK badging output."""
import argparse
from pathlib import Path
import re
import sys


def verify(text, expected):
    if type(expected) is not int or not 2 <= expected <= 2100000000:
        raise ValueError("invalid expected field version")
    rows = [line for line in text.splitlines() if line.startswith("package:")]
    if len(rows) != 1:
        raise ValueError("missing or repeated package identity")
    row = rows[0]
    for key, value in (("name", "com.altamam.app.acceptance"),
                       ("versionCode", str(expected)),
                       ("versionName", f"1.0-field.{expected}")):
        matches = re.findall(r"(?<!\S)" + key + r"='([^']*)'(?=\s|$)", row)
        if matches != [value]:
            raise ValueError("unexpected field APK " + key)
    return expected


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("badging", type=Path)
    parser.add_argument("expected", type=int)
    args = parser.parse_args()
    try:
        value = verify(args.badging.read_text(encoding="utf-8"), args.expected)
    except (OSError, ValueError):
        print("FAIL: field APK version identity", file=sys.stderr)
        return 1
    print(f"PASS: field APK version {value}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
