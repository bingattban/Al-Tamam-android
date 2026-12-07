"""Offline Cloud Pilot delivery check. Never extracts, installs or contacts staging."""
import argparse
import hashlib
import hmac
import re
import stat
import zipfile
from pathlib import Path

APK = "Al-Tamam-Cloud-Pilot-debug.apk"
SOURCE = "SOURCE_COMMIT.txt"
SUMS = "SHA256SUMS"
MAX_APK = 128 * 1024 * 1024
MAX_ARCHIVE = MAX_APK + 1024 * 1024


def require(ok):
    if not ok:
        raise ValueError("Invalid Cloud Pilot artifact or source evidence")


def digest(stream, maximum):
    result = hashlib.sha256()
    count = 0
    while True:
        chunk = stream.read(65536)
        if not chunk:
            break
        count += len(chunk)
        require(count <= maximum)
        result.update(chunk)
    return result.hexdigest(), count


def verify(path, expected_source, expected_archive=None):
    require(re.fullmatch(r"[0-9a-f]{40}", expected_source) is not None)
    if expected_archive is not None:
        require(re.fullmatch(r"[0-9a-f]{64}", expected_archive) is not None)
    with Path(path).open("rb") as stream:
        stream.seek(0, 2)
        require(0 < stream.tell() <= MAX_ARCHIVE)
        stream.seek(0)
        if expected_archive is not None:
            actual, _ = digest(stream, MAX_ARCHIVE)
            require(hmac.compare_digest(actual, expected_archive))
            stream.seek(0)
        with zipfile.ZipFile(stream) as bundle:
            entries = bundle.infolist()
            require(len(entries) == 3 and {e.filename for e in entries} == {APK, SOURCE, SUMS})
            sizes = {APK: MAX_APK, SOURCE: 41, SUMS: 512}
            for entry in entries:
                mode = (entry.external_attr >> 16) & 0xffff
                require(not entry.is_dir() and not (entry.flag_bits & 1))
                require(stat.S_IFMT(mode) in (0, stat.S_IFREG))
                require(0 < entry.file_size <= sizes[entry.filename])
            source = bundle.read(SOURCE)
            require(source == (expected_source + "\n").encode("ascii"))
            with bundle.open(APK) as apk:
                apk_hash, size = digest(apk, MAX_APK)
            require(size == bundle.getinfo(APK).file_size)
            source_hash = hashlib.sha256(source).hexdigest()
            expected = (f"{apk_hash}  {APK}\n{source_hash}  {SOURCE}\n").encode("ascii")
            require(bundle.read(SUMS) == expected)
    return apk_hash


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("archive", type=Path)
    parser.add_argument("--expected-source", required=True, help="Actual checkout SHA from trusted CI log")
    parser.add_argument("--expected-archive-sha256", help="Optional independently obtained ZIP digest")
    args = parser.parse_args()
    try:
        verify(args.archive, args.expected_source, args.expected_archive_sha256)
    except (OSError, ValueError, RuntimeError, zipfile.BadZipFile, NotImplementedError, EOFError):
        parser.exit(1, "CLOUD_PILOT_ARTIFACT_REJECTED\n")
    print("CLOUD_PILOT_ARTIFACT_MATCH (not live acceptance or release signature)")


if __name__ == "__main__":
    main()
