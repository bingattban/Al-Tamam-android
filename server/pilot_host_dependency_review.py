"""Offline dependency metadata review for a separately trusted pilot venv.

Not a package installer, vulnerability scanner, or proof of package integrity.
Run only with an independently provisioned, trusted interpreter. Never import
third-party packages or invoke pip, subprocesses, database or network services.
"""
import argparse
import hashlib
import hmac
from importlib import metadata
import json
import os
from pathlib import Path
import re
import ssl
import stat
import sys
import sysconfig

MAX_APPROVAL = 128 * 1024
MAX_DISTRIBUTIONS = 256
REQUIRED = frozenset(('psycopg', 'pyjwt', 'cryptography'))
FORMAT = 'altamam-pilot-dependency-review-v1'


def normalized_name(value):
    if type(value) is not str or not re.fullmatch(r'[A-Za-z0-9][A-Za-z0-9._-]{0,127}', value):
        raise ValueError('invalid distribution name')
    return re.sub(r'[-_.]+', '-', value).lower()


def inventory(paths):
    versions = {}
    for dist in metadata.distributions(path=list(dict.fromkeys(map(str, paths)))):
        name = normalized_name(dist.metadata.get('Name'))
        version = dist.version
        if (name in versions or type(version) is not str or
            not re.fullmatch(r'[A-Za-z0-9][A-Za-z0-9.!+_-]{0,127}', version)):
            raise ValueError('invalid or duplicate distribution')
        versions[name] = version
        if len(versions) > MAX_DISTRIBUTIONS:
            raise ValueError('distribution budget exceeded')
    if not REQUIRED <= versions.keys():
        raise ValueError('required runtime dependency absent')
    return dict(sorted(versions.items()))


def snapshot(paths, *, python_version, openssl_version):
    return dict(format=FORMAT, python=python_version, openssl=openssl_version,
                distributions=inventory(paths))


def canonical(value):
    return (json.dumps(value, sort_keys=True, ensure_ascii=True,
                       separators=(',', ':'))+'\n').encode('ascii')


def compare(observed, approved_bytes, expected_sha256):
    if (type(approved_bytes) is not bytes or not 0 < len(approved_bytes) <= MAX_APPROVAL or
        type(expected_sha256) is not str or not re.fullmatch(r'[0-9a-f]{64}', expected_sha256) or
        not hmac.compare_digest(hashlib.sha256(approved_bytes).hexdigest(), expected_sha256)):
        raise ValueError('dependency approval digest rejected')
    if canonical(observed) != approved_bytes:
        raise ValueError('dependency metadata differs from independent approval')


def read_approval(path):
    target = Path(path)
    if not target.is_absolute() or target != target.resolve(strict=True):
        raise ValueError('canonical absolute approval path required')
    fd = os.open(target, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK | os.O_CLOEXEC)
    try:
        before = os.fstat(fd)
        if (not stat.S_ISREG(before.st_mode) or before.st_nlink != 1 or
            not 0 < before.st_size <= MAX_APPROVAL):
            raise ValueError('invalid approval file')
        with os.fdopen(fd, 'rb', closefd=False) as stream:
            data = stream.read(MAX_APPROVAL+1)
        after = os.fstat(fd)
        if (len(data) != before.st_size or
            (before.st_size, before.st_mtime_ns, before.st_ctime_ns) !=
            (after.st_size, after.st_mtime_ns, after.st_ctime_ns)):
            raise ValueError('approval changed during read')
        return data
    finally:
        os.close(fd)


def current_snapshot():
    if sys.platform != 'linux' or not sys.flags.isolated or sys.prefix == sys.base_prefix:
        raise ValueError('isolated Linux venv required')
    prefix = Path(sys.prefix).resolve(strict=True)
    # The operator must independently trust the interpreter, venv and its startup files.
    cfg = (prefix/'pyvenv.cfg').read_text(encoding='utf-8')
    settings = [line.partition('=')[2].strip().lower() for line in cfg.splitlines()
                if line.partition('=')[0].strip().lower() == 'include-system-site-packages']
    if settings != ['false']:
        raise ValueError('system site packages must be disabled')
    paths = [Path(sysconfig.get_path(key)).resolve(strict=True) for key in ('purelib', 'platlib')]
    if any(not path.is_relative_to(prefix) for path in paths):
        raise ValueError('venv metadata path outside prefix')
    return snapshot(paths, python_version=sys.version.split()[0],
                    openssl_version=ssl.OPENSSL_VERSION)


def main(argv=None):
    parser = argparse.ArgumentParser(description='Offline dependency metadata review; no installation')
    parser.add_argument('--approval', required=True)
    parser.add_argument('--expected-sha256', required=True)
    args = parser.parse_args(argv)
    try:
        compare(current_snapshot(), read_approval(args.approval), args.expected_sha256)
    except Exception:
        print('PILOT_DEPENDENCY_REVIEW_REJECTED')
        return 1
    print('PILOT_DEPENDENCY_METADATA_MATCH; PACKAGE_INTEGRITY_AND_DEPLOYMENT_NOT_VERIFIED')
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
