"""Offline exact site-packages inventory review of a trusted installed Linux venv.

This is a point-in-time on-disk measurement, not a secure interpreter bootstrap.
Run with independently trusted startup files, source and frozen directories.
No install, service start, database connection or deployment.
"""
import argparse
import hashlib
import hmac
import json
import os
from pathlib import Path
import stat
import sys
import sysconfig

import pilot_host_dependency_review as dependency
import pilot_host_native_mappings as mappings
from pilot_host_wheelhouse_review import fingerprint, unique

FORMAT = 'altamam-pilot-installed-files-review-v1'
MAX_MANIFEST = 8 * 1024 * 1024
MAX_ENTRIES = 20000
MAX_FILE = 128 * 1024 * 1024
MAX_TOTAL = 2 * 1024 * 1024 * 1024


def read_manifest(path):
    if not mappings.canonical_path(path) or Path(path) != Path(path).resolve(strict=True):
        raise ValueError('canonical manifest path required')
    fd = os.open(path, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK | os.O_CLOEXEC)
    try:
        before = os.fstat(fd)
        if (not stat.S_ISREG(before.st_mode) or before.st_nlink != 1 or
                not 0 < before.st_size <= MAX_MANIFEST):
            raise ValueError('invalid manifest file')
        with os.fdopen(fd, 'rb', closefd=False) as stream:
            data = stream.read(MAX_MANIFEST + 1)
        if (len(data) != before.st_size or fingerprint(before) != fingerprint(os.fstat(fd)) or
                fingerprint(before) != fingerprint(os.stat(path, follow_symlinks=False))):
            raise ValueError('manifest changed')
        return data
    finally:
        os.close(fd)


def load_approval(data, digest, mappings_digest):
    if (type(data) is not bytes or not 0 < len(data) <= MAX_MANIFEST or
            not isinstance(digest, str) or not mappings.HEX.fullmatch(digest) or
            not hmac.compare_digest(hashlib.sha256(data).hexdigest(), digest)):
        raise ValueError('installed file approval digest rejected')
    approved = json.loads(data, object_pairs_hook=unique)
    if (type(approved) is not dict or set(approved) != {'format', 'mappings_sha256', 'roots', 'directories', 'files'} or
            approved['format'] != FORMAT or approved['mappings_sha256'] != mappings_digest or
            dependency.canonical(approved) != data):
        raise ValueError('invalid installed file approval or mapping binding')
    roots, dirs, files = approved['roots'], approved['directories'], approved['files']
    for entries in (roots, dirs):
        if (type(entries) is not list or not all(mappings.canonical_path(p) for p in entries) or
                entries != sorted(set(entries))):
            raise ValueError('invalid approved directory list')
    if not 0 < len(roots) <= 2 or not set(roots) <= set(dirs):
        raise ValueError('invalid approved roots')
    if any(a != b and a.startswith(b + '/') for a in roots for b in roots):
        raise ValueError('overlapping roots')
    if type(files) is not dict or not files or len(files) + len(dirs) > MAX_ENTRIES:
        raise ValueError('invalid installed file inventory')
    directory_set = set(dirs)
    total = 0
    for path in dirs:
        if path not in roots and str(Path(path).parent) not in directory_set:
            raise ValueError('unapproved directory parent')
    for path, entry in files.items():
        if (not mappings.canonical_path(path) or path in directory_set or
                str(Path(path).parent) not in directory_set or type(entry) is not dict or
                set(entry) != {'size', 'sha256'} or type(entry['size']) is not int or
                not 0 <= entry['size'] <= MAX_FILE or type(entry['sha256']) is not str or
                not mappings.HEX.fullmatch(entry['sha256'])):
            raise ValueError('invalid installed file entry')
        total += entry['size']
    if total > MAX_TOTAL:
        raise ValueError('installed file budget exceeded')
    return approved


def current_roots():
    if (sys.platform != 'linux' or not sys.flags.isolated or not sys.dont_write_bytecode or
            sys.prefix == sys.base_prefix):
        raise ValueError('isolated Linux venv with bytecode writes disabled required')
    prefix = Path(sys.prefix).resolve(strict=True)
    paths = set()
    for key in ('purelib', 'platlib'):
        path = Path(sysconfig.get_path(key))
        if (path != path.resolve(strict=True) or path == prefix or not path.is_relative_to(prefix)):
            raise ValueError('invalid site-packages root')
        paths.add(str(path))
    return sorted(paths)


def inventory(roots):
    observed = {}
    pending = list(roots)
    while pending:
        name = pending.pop()
        info = os.stat(name, follow_symlinks=False)
        if name in observed or not mappings.canonical_path(name):
            raise ValueError('invalid observed path')
        if stat.S_ISDIR(info.st_mode):
            if Path(name) != Path(name).resolve(strict=True):
                raise ValueError('noncanonical observed directory')
            with os.scandir(name) as entries:
                for entry in entries:
                    pending.append(entry.path)
                    if len(pending) + len(observed) + 1 > MAX_ENTRIES:
                        raise ValueError('observed inventory budget exceeded')
        elif not stat.S_ISREG(info.st_mode) or info.st_nlink != 1:
            raise ValueError('link or special installed file rejected')
        observed[name] = fingerprint(info)
        if len(observed) > MAX_ENTRIES:
            raise ValueError('observed inventory budget exceeded')
    return observed


def verify_file(path, expected, observed):
    fd = os.open(path, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK | os.O_CLOEXEC)
    try:
        before = os.fstat(fd)
        if (not stat.S_ISREG(before.st_mode) or before.st_nlink != 1 or
                before.st_size != expected['size'] or fingerprint(before) != observed):
            raise ValueError('installed file identity or size mismatch')
        sha = hashlib.sha256()
        remaining = expected['size']
        while remaining:
            block = os.read(fd, min(1024 * 1024, remaining))
            if not block:
                raise ValueError('truncated installed file')
            sha.update(block)
            remaining -= len(block)
        if (os.read(fd, 1) or fingerprint(before) != fingerprint(os.fstat(fd)) or
                fingerprint(before) != fingerprint(os.stat(path, follow_symlinks=False))):
            raise ValueError('installed file changed')
        if not hmac.compare_digest(sha.hexdigest(), expected['sha256']):
            raise ValueError('installed file digest mismatch')
    finally:
        os.close(fd)


def verify(*, approval, expected_sha256, mappings_approval, mappings_sha256,
           native_approval, native_sha256, target_approval, target_sha256):
    approved = load_approval(approval, expected_sha256, mappings_sha256)
    roots = current_roots()
    if roots != approved['roots']:
        raise ValueError('actual site-packages roots mismatch')
    observed = inventory(roots)
    dirs = {name for name, info in observed.items() if stat.S_ISDIR(info[2])}
    files = set(observed) - dirs
    if dirs != set(approved['directories']) or files != set(approved['files']):
        raise ValueError('installed file inventory mismatch')
    for name in sorted(files):
        verify_file(name, approved['files'][name], observed[name])
    if inventory(roots) != observed:
        raise ValueError('installed inventory changed during review')
    # Import native dependencies only after this point-in-time disk check.
    mappings.verify(approval=mappings_approval, expected_sha256=mappings_sha256,
                    native_approval=native_approval, native_sha256=native_sha256,
                    target_approval=target_approval, target_sha256=target_sha256)
    if inventory(roots) != observed:
        raise ValueError('installed inventory changed during native review')
    return len(files)


def main(argv=None):
    parser = argparse.ArgumentParser(description='Review installed site-packages files; no deployment')
    for name in ('approval', 'expected-sha256', 'mappings-approval', 'mappings-sha256',
                 'native-approval', 'native-sha256', 'target-approval', 'target-sha256'):
        parser.add_argument('--'+name, required=True)
    args = parser.parse_args(argv)
    try:
        verify(approval=read_manifest(args.approval), expected_sha256=args.expected_sha256,
               mappings_approval=dependency.read_approval(args.mappings_approval),
               mappings_sha256=args.mappings_sha256,
               native_approval=dependency.read_approval(args.native_approval),
               native_sha256=args.native_sha256,
               target_approval=dependency.read_approval(args.target_approval),
               target_sha256=args.target_sha256)
    except Exception:
        print('PILOT_INSTALLED_FILES_REJECTED')
        return 1
    print('PILOT_INSTALLED_FILES_MATCH; STARTUP_TRUST_AND_DEPLOYMENT_NOT_VERIFIED')
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
