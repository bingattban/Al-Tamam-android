"""Review on-disk ELF files backing executable mappings in a trusted pilot venv.

The process must already be trusted: imports precede this measurement. This
does not hash live memory, prove a dependency graph or approve deployment.
Run on Linux with frozen, independently reviewed interpreter and libraries.
"""
import argparse
import hashlib
import hmac
import json
import os
from pathlib import Path
import re
import stat

import pilot_host_dependency_review as dependency
import pilot_host_native_review as native
from pilot_host_wheelhouse_review import fingerprint, unique

FORMAT = 'altamam-pilot-native-mappings-review-v1'
MAX_MAPS = 2 * 1024 * 1024
MAX_FILES = 256
MAX_FILE = 128 * 1024 * 1024
MAX_TOTAL = 1024 * 1024 * 1024
HEX = re.compile(r'[0-9a-f]{64}')


def canonical_path(value):
    return (type(value) is str and 0 < len(value) <= 1024 and
            value.startswith('/') and value != '/' and
            all(part not in ('', '.', '..') for part in value[1:].split('/')) and
            '\\' not in value and not value.endswith(' (deleted)') and
            not any(ord(c) < 32 or ord(c) == 127 for c in value))


def load_approval(data, expected_sha256, native_sha256):
    if (type(data) is not bytes or not 0 < len(data) <= dependency.MAX_APPROVAL or
            not isinstance(expected_sha256, str) or not HEX.fullmatch(expected_sha256) or
            not hmac.compare_digest(hashlib.sha256(data).hexdigest(), expected_sha256)):
        raise ValueError('mapping approval digest rejected')
    approved = json.loads(data, object_pairs_hook=unique)
    if (type(approved) is not dict or
            set(approved) != {'format', 'native_sha256', 'files'} or
            approved['format'] != FORMAT or approved['native_sha256'] != native_sha256 or
            dependency.canonical(approved) != data):
        raise ValueError('invalid mapping approval or native binding')
    files = approved['files']
    if type(files) is not dict or not 0 < len(files) <= MAX_FILES:
        raise ValueError('invalid mapped file inventory')
    total = 0
    for name, entry in files.items():
        if (not canonical_path(name) or type(entry) is not dict or
                set(entry) != {'size', 'sha256'} or type(entry['size']) is not int or
                not 4 <= entry['size'] <= MAX_FILE or
                type(entry['sha256']) is not str or not HEX.fullmatch(entry['sha256'])):
            raise ValueError('invalid mapped file entry')
        total += entry['size']
    if total > MAX_TOTAL:
        raise ValueError('mapped file budget exceeded')
    return files


def parse_maps(data):
    if type(data) is not bytes or not 0 < len(data) <= MAX_MAPS:
        raise ValueError('invalid process maps')
    result = {}
    for line in data.decode('utf-8').splitlines():
        parts = line.split(maxsplit=5)
        if len(parts) < 5:
            raise ValueError('invalid mapping row')
        address, perms, offset, device, inode = parts[:5]
        if (not re.fullmatch(r'[0-9a-f]+-[0-9a-f]+', address) or
                not re.fullmatch(r'[r-][w-][x-][ps]', perms) or
                not re.fullmatch(r'[0-9a-f]+', offset) or
                not re.fullmatch(r'[0-9a-f]+:[0-9a-f]+', device) or
                not re.fullmatch(r'[0-9]+', inode)):
            raise ValueError('invalid mapping row')
        if perms[2] != 'x':
            continue
        major, minor = (int(x, 16) for x in device.split(':'))
        identity = (major, minor, int(inode))
        name = parts[5] if len(parts) == 6 else ''
        if perms[1] == 'w':
            raise ValueError('writable executable mapping rejected')
        if name in ('[vdso]', '[vsyscall]') and identity == (0, 0, 0):
            continue
        if not canonical_path(name) or identity[2] == 0:
            raise ValueError('unverifiable executable mapping')
        if name in result and result[name] != identity:
            raise ValueError('mapped path identity conflict')
        result[name] = identity
        if len(result) > MAX_FILES:
            raise ValueError('mapping count exceeded')
    if not result:
        raise ValueError('empty executable file inventory')
    return result


def read_maps():
    with open('/proc/self/maps', 'rb') as stream:
        return parse_maps(stream.read(MAX_MAPS + 1))


def identity(info):
    return os.major(info.st_dev), os.minor(info.st_dev), info.st_ino


def verify_file(name, expected, mapped_identity):
    path = Path(name)
    if path != path.resolve(strict=True):
        raise ValueError('noncanonical mapped path')
    fd = os.open(path, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK | os.O_CLOEXEC)
    try:
        before = os.fstat(fd)
        if (not stat.S_ISREG(before.st_mode) or identity(before) != mapped_identity or
                before.st_size != expected['size']):
            raise ValueError('mapped file identity or size mismatch')
        magic = os.read(fd, 4)
        if magic != b'\x7fELF':
            raise ValueError('non-ELF executable mapping')
        sha = hashlib.sha256(magic)
        remaining = expected['size'] - 4
        while remaining:
            block = os.read(fd, min(1024 * 1024, remaining))
            if not block:
                raise ValueError('truncated mapped file')
            sha.update(block)
            remaining -= len(block)
        if (os.read(fd, 1) or fingerprint(before) != fingerprint(os.fstat(fd)) or
                fingerprint(before) != fingerprint(os.stat(path, follow_symlinks=False))):
            raise ValueError('mapped file changed during review')
        if not hmac.compare_digest(sha.hexdigest(), expected['sha256']):
            raise ValueError('mapped file digest mismatch')
    finally:
        os.close(fd)


def verify(*, approval, expected_sha256, native_approval, native_sha256,
           target_approval, target_sha256):
    files = load_approval(approval, expected_sha256, native_sha256)
    native.verify(approval=native_approval, expected_sha256=native_sha256,
                  target_approval=target_approval, target_sha256=target_sha256)
    observed = read_maps()
    if set(observed) != set(files):
        raise ValueError('mapped file inventory mismatch')
    for name in sorted(files):
        verify_file(name, files[name], observed[name])
    if read_maps() != observed:
        raise ValueError('executable file inventory changed during review')
    return len(files)


def main(argv=None):
    parser = argparse.ArgumentParser(description='Review executable backing files; no deployment')
    for name in ('approval', 'expected-sha256', 'native-approval', 'native-sha256',
                 'target-approval', 'target-sha256'):
        parser.add_argument('--'+name, required=True)
    args = parser.parse_args(argv)
    try:
        verify(approval=dependency.read_approval(args.approval),
               expected_sha256=args.expected_sha256,
               native_approval=dependency.read_approval(args.native_approval),
               native_sha256=args.native_sha256,
               target_approval=dependency.read_approval(args.target_approval),
               target_sha256=args.target_sha256)
    except Exception:
        print('PILOT_NATIVE_MAPPINGS_REJECTED')
        return 1
    print('PILOT_NATIVE_MAPPINGS_MATCH; MEMORY_LINK_GRAPH_AND_DEPLOYMENT_NOT_VERIFIED')
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
