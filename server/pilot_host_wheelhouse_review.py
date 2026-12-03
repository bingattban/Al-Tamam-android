"""Offline review of a dedicated wheelhouse against independently approved hashes.

Checks exact archive bytes, not provenance, vulnerabilities, wheel compatibility,
dependency resolution or the installed environment. Never opens a wheel as a
ZIP, extracts it, installs packages, or uses network/database services.
The directory and its ancestors must be trusted and frozen during review.
"""
import argparse
import hashlib
import hmac
import json
import os
from pathlib import Path
import re
import stat

from pilot_host_dependency_review import canonical, normalized_name, read_approval, REQUIRED, MAX_APPROVAL

FORMAT = 'altamam-pilot-wheelhouse-review-v1'
MAX_WHEELS = 128
MAX_WHEEL_BYTES = 128 * 1024 * 1024
MAX_TOTAL_BYTES = 512 * 1024 * 1024
CHUNK = 1024 * 1024
WHEEL_NAME = re.compile(r'([A-Za-z0-9_]+)-([A-Za-z0-9_.!+]+)(?:-([0-9][A-Za-z0-9_]*))?-[A-Za-z0-9_.]+-[A-Za-z0-9_.]+-[A-Za-z0-9_.]+\.whl')


def unique(pairs):
    result = {}
    for key, value in pairs:
        if key in result:
            raise ValueError('duplicate approval key')
        result[key] = value
    return result


def parse_approval(data, expected_sha256):
    if (type(data) is not bytes or not 0 < len(data) <= MAX_APPROVAL or
        type(expected_sha256) is not str or not re.fullmatch(r'[0-9a-f]{64}', expected_sha256) or
        not hmac.compare_digest(hashlib.sha256(data).hexdigest(), expected_sha256)):
        raise ValueError('wheelhouse approval digest rejected')
    approved = json.loads(data, object_pairs_hook=unique)
    if (type(approved) is not dict or approved.keys() != {'format', 'wheels'} or
        approved['format'] != FORMAT or canonical(approved) != data):
        raise ValueError('invalid wheelhouse approval')
    wheels = approved['wheels']
    if type(wheels) is not dict or not 0 < len(wheels) <= MAX_WHEELS:
        raise ValueError('invalid wheel inventory')
    names = set()
    total = 0
    for filename, entry in wheels.items():
        match = WHEEL_NAME.fullmatch(filename) if len(filename) <= 255 else None
        if not match or type(entry) is not dict or entry.keys() != {'size', 'sha256'}:
            raise ValueError('invalid wheel entry')
        name = normalized_name(match.group(1))
        if name in names:
            raise ValueError('multiple wheels for one distribution')
        names.add(name)
        size = entry['size']
        checksum = entry['sha256']
        if (type(size) is not int or not 0 < size <= MAX_WHEEL_BYTES or
            type(checksum) is not str or not re.fullmatch(r'[0-9a-f]{64}', checksum)):
            raise ValueError('invalid wheel size or hash')
        total += size
    if total > MAX_TOTAL_BYTES or not REQUIRED <= names:
        raise ValueError('wheelhouse budget or required dependency rejected')
    return wheels


def fingerprint(info):
    return (info.st_dev, info.st_ino, info.st_mode, info.st_nlink,
            info.st_size, info.st_mtime_ns, info.st_ctime_ns)


def verify_wheel(directory, filename, entry):
    fd = os.open(filename, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK | os.O_CLOEXEC,
                 dir_fd=directory)
    try:
        before = os.fstat(fd)
        if (not stat.S_ISREG(before.st_mode) or before.st_nlink != 1 or
            before.st_size != entry['size']):
            raise ValueError('invalid wheel file')
        sha = hashlib.sha256()
        remaining = entry['size']
        while remaining:
            block = os.read(fd, min(CHUNK, remaining))
            if not block:
                raise ValueError('truncated wheel')
            sha.update(block)
            remaining -= len(block)
        if os.read(fd, 1) or fingerprint(before) != fingerprint(os.fstat(fd)):
            raise ValueError('wheel changed during read')
        if not hmac.compare_digest(sha.hexdigest(), entry['sha256']):
            raise ValueError('wheel hash mismatch')
        if fingerprint(before) != fingerprint(os.stat(filename, dir_fd=directory, follow_symlinks=False)):
            raise ValueError('wheel path changed')
    finally:
        os.close(fd)


def verify(path, *, approval, expected_sha256):
    wheels = parse_approval(approval, expected_sha256)
    root = Path(path)
    if not root.is_absolute() or root != root.resolve(strict=True):
        raise ValueError('canonical absolute wheelhouse path required')
    directory = os.open(root, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW | os.O_CLOEXEC)
    try:
        before = os.fstat(directory)
        if set(os.listdir(directory)) != wheels.keys():
            raise ValueError('unexpected or missing wheelhouse entry')
        for filename, entry in sorted(wheels.items()):
            verify_wheel(directory, filename, entry)
        if (set(os.listdir(directory)) != wheels.keys() or
            fingerprint(before) != fingerprint(os.fstat(directory)) or
            fingerprint(before) != fingerprint(os.stat(root, follow_symlinks=False))):
            raise ValueError('wheelhouse changed during review')
    finally:
        os.close(directory)
    return len(wheels)


def main(argv=None):
    parser = argparse.ArgumentParser(description='Offline wheelhouse hash verification; no installation')
    parser.add_argument('--wheelhouse', required=True)
    parser.add_argument('--approval', required=True)
    parser.add_argument('--expected-sha256', required=True)
    args = parser.parse_args(argv)
    try:
        verify(args.wheelhouse, approval=read_approval(args.approval),
               expected_sha256=args.expected_sha256)
    except Exception:
        print('PILOT_WHEELHOUSE_REVIEW_REJECTED')
        return 1
    print('PILOT_WHEELHOUSE_HASHES_MATCH; INSTALLATION_AND_DEPLOYMENT_NOT_VERIFIED')
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
