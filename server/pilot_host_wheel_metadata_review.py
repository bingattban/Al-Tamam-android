"""Offline review of bounded wheel metadata from digest-approved archive bytes.

Does not extract, install, import, execute or resolve packages. Checks all regular archive files against RECORD in a strict unsigned-wheel
profile; does not validate dependency requirements or actual host compatibility.
Only use an independently approved wheel inventory and a trusted, frozen path.
"""
import argparse
import base64
import csv
from email import policy
from email.parser import BytesParser
import hashlib
import hmac
import io
import os
from pathlib import Path
import re
import stat
import zipfile

from pilot_host_dependency_review import normalized_name, read_approval
from pilot_host_wheelhouse_review import parse_approval, fingerprint, WHEEL_NAME
from pilot_host_wheel_target_review import wheel_tags, TAG

MAX_MEMBERS = 20000
MAX_EXPANDED = 512 * 1024 * 1024
MAX_METADATA = 1024 * 1024
MAX_WHEEL_HEADER = 64 * 1024
MAX_RECORD = 8 * 1024 * 1024


def single(message, key):
    values = message.get_all(key, [])
    if len(values) != 1 or not values[0] or '\n' in str(values[0]) or '\r' in str(values[0]):
        raise ValueError('invalid singleton wheel header')
    return str(values[0])


def headers(archive, member, limit):
    if not 0 < member.file_size <= limit:
        raise ValueError('wheel header size rejected')
    with archive.open(member) as stream:
        data = stream.read(limit + 1)
    if len(data) != member.file_size:
        raise ValueError('wheel header read rejected')
    message = BytesParser(policy=policy.default).parsebytes(data)
    if message.defects or message.is_multipart():
        raise ValueError('malformed wheel header')
    return message


def member_inventory(archive):
    members = archive.infolist()
    if not 0 < len(members) <= MAX_MEMBERS:
        raise ValueError('wheel member count rejected')
    entries = {}
    total = 0
    for member in members:
        name = member.filename
        parts = name.rstrip('/').split('/')
        if (name != member.orig_filename or not name or len(name) > 1024 or
            '\\' in name or ':' in name or
            any(ord(char) < 32 or ord(char) == 127 for char in name) or
            any(part in ('', '.', '..') for part in parts) or name in entries or
            member.flag_bits & 1 or
            member.compress_type not in (zipfile.ZIP_STORED, zipfile.ZIP_DEFLATED)):
            raise ValueError('unsafe or duplicate wheel member')
        kind = stat.S_IFMT(member.external_attr >> 16) if member.create_system == 3 else 0
        if kind not in (0, stat.S_IFDIR if member.is_dir() else stat.S_IFREG):
            raise ValueError('nonregular wheel member')
        total += member.file_size
        if total > MAX_EXPANDED:
            raise ValueError('wheel expansion budget exceeded')
        entries[name] = member
    return entries


def verify_record(archive, entries, record_path):
    """Require exact file coverage and verify strong URL-safe RECORD hashes."""
    record = entries[record_path]
    if not 0 < record.file_size <= MAX_RECORD:
        raise ValueError('wheel RECORD size rejected')
    with archive.open(record) as stream:
        data = stream.read(MAX_RECORD + 1)
    if len(data) != record.file_size:
        raise ValueError('wheel RECORD read rejected')
    # Strict pilot profile: unsigned wheels only; every regular file is covered.
    expected = {name for name, member in entries.items() if not member.is_dir()}
    if record_path+'.jws' in expected or record_path+'.p7s' in expected:
        raise ValueError('signed wheel outside pilot profile')
    rows = csv.reader(io.StringIO(data.decode('utf-8'), newline=''), strict=True)
    seen = set()
    for row in rows:
        if len(row) != 3 or len(seen) >= MAX_MEMBERS:
            raise ValueError('invalid wheel RECORD row')
        name, checksum, size = row
        if name not in expected or name in seen:
            raise ValueError('unknown or duplicate wheel RECORD path')
        seen.add(name)
        if name == record_path:
            if checksum or size:
                raise ValueError('wheel RECORD self entry must be empty')
            continue
        member = entries[name]
        algorithm, sep, encoded = checksum.partition('=')
        if (not sep or algorithm not in ('sha256', 'sha384', 'sha512') or
            not re.fullmatch(r'[A-Za-z0-9_-]+', encoded) or
            size != str(member.file_size)):
            raise ValueError('wheel RECORD hash or size rejected')
        digest = hashlib.new(algorithm)
        remaining = member.file_size
        with archive.open(member) as stream:
            while remaining:
                block = stream.read(min(1024 * 1024, remaining))
                if not block:
                    raise ValueError('truncated wheel RECORD member')
                digest.update(block)
                remaining -= len(block)
            if stream.read(1):
                raise ValueError('wheel RECORD member exceeds declared size')
        actual = base64.urlsafe_b64encode(digest.digest()).rstrip(b'=').decode('ascii')
        if not hmac.compare_digest(actual, encoded):
            raise ValueError('wheel RECORD digest mismatch')
    if seen != expected:
        raise ValueError('wheel RECORD coverage mismatch')


def inspect_bytes(filename, data):
    match = WHEEL_NAME.fullmatch(filename)
    if not match:
        raise ValueError('invalid wheel filename')
    name, version = normalized_name(match.group(1)), match.group(2)
    with zipfile.ZipFile(io.BytesIO(data), 'r') as archive:
        entries = member_inventory(archive)
        roots = {path.split('/')[0] for path in entries
                 if path.split('/')[0].endswith('.dist-info')}
        if len(roots) != 1:
            raise ValueError('expected one dist-info directory')
        root = roots.pop()
        stem = root[:-len('.dist-info')]
        dist, sep, release = stem.rpartition('-')
        if not sep or normalized_name(dist) != name or release != version:
            raise ValueError('dist-info identity mismatch')
        names = [root + '/' + item for item in ('METADATA', 'WHEEL', 'RECORD')]
        if any(path not in entries or entries[path].is_dir() or
               entries[path].file_size == 0 for path in names):
            raise ValueError('required wheel metadata absent')
        metadata = headers(archive, entries[names[0]], MAX_METADATA)
        wheel = headers(archive, entries[names[1]], MAX_WHEEL_HEADER)
        if (normalized_name(single(metadata, 'Name')) != name or
            single(metadata, 'Version') != version or
            not re.fullmatch(r'2\.[0-9]+|1\.[0-9]+', single(metadata, 'Metadata-Version'))):
            raise ValueError('internal wheel identity mismatch')
        if (single(wheel, 'Wheel-Version') != '1.0' or
            single(wheel, 'Root-Is-Purelib') not in ('true', 'false')):
            raise ValueError('unsupported wheel header')
        tags = [str(tag) for tag in wheel.get_all('Tag', [])]
        if (len(tags) != len(set(tags)) or any(not TAG.fullmatch(tag) for tag in tags) or
            set(tags) != wheel_tags(filename)):
            raise ValueError('internal wheel tags mismatch')
        verify_record(archive, entries, names[2])
        requires_python = metadata.get_all('Requires-Python', [])
        if len(requires_python) > 1:
            raise ValueError('duplicate Requires-Python')
        return dict(name=name, version=version,
                    requires_python=str(requires_python[0]) if requires_python else '',
                    requires_dist=[str(value) for value in metadata.get_all('Requires-Dist', [])],
                    provides_extra=[str(value) for value in metadata.get_all('Provides-Extra', [])])


def inspect_file(directory, filename, entry):
    fd = os.open(filename, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK | os.O_CLOEXEC,
                 dir_fd=directory)
    try:
        before = os.fstat(fd)
        if (not stat.S_ISREG(before.st_mode) or before.st_nlink != 1 or
            before.st_size != entry['size']):
            raise ValueError('invalid wheel file')
        # Hash and inspect exactly the same bounded immutable snapshot.
        with os.fdopen(fd, 'rb', closefd=False) as stream:
            data = stream.read(entry['size'] + 1)
        if (len(data) != entry['size'] or
            not hmac.compare_digest(hashlib.sha256(data).hexdigest(), entry['sha256'])):
            raise ValueError('wheel digest mismatch')
        result = inspect_bytes(filename, data)
        if (fingerprint(before) != fingerprint(os.fstat(fd)) or
            fingerprint(before) != fingerprint(os.stat(filename, dir_fd=directory, follow_symlinks=False))):
            raise ValueError('wheel changed during review')
        return result
    finally:
        os.close(fd)


def collect(path, *, approval, expected_sha256):
    wheels = parse_approval(approval, expected_sha256)
    root = Path(path)
    if not root.is_absolute() or root != root.resolve(strict=True):
        raise ValueError('canonical absolute wheelhouse path required')
    directory = os.open(root, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW | os.O_CLOEXEC)
    try:
        before = os.fstat(directory)
        if set(os.listdir(directory)) != wheels.keys():
            raise ValueError('wheelhouse inventory mismatch')
        evidence = [inspect_file(directory, filename, entry)
                    for filename, entry in sorted(wheels.items())]
        if (set(os.listdir(directory)) != wheels.keys() or
            fingerprint(before) != fingerprint(os.fstat(directory)) or
            fingerprint(before) != fingerprint(os.stat(root, follow_symlinks=False))):
            raise ValueError('wheelhouse changed during review')
    finally:
        os.close(directory)
    return evidence


def verify(path, *, approval, expected_sha256):
    return len(collect(path, approval=approval, expected_sha256=expected_sha256))


def main(argv=None):
    parser = argparse.ArgumentParser(description='Offline wheel metadata review; no installation')
    parser.add_argument('--wheelhouse', required=True)
    parser.add_argument('--approval', required=True)
    parser.add_argument('--expected-sha256', required=True)
    args = parser.parse_args(argv)
    try:
        verify(args.wheelhouse, approval=read_approval(args.approval),
               expected_sha256=args.expected_sha256)
    except Exception:
        print('PILOT_WHEEL_METADATA_REVIEW_REJECTED')
        return 1
    print('PILOT_WHEEL_METADATA_AND_RECORD_MATCH; DEPENDENCY_AND_INSTALLATION_NOT_VERIFIED')
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
