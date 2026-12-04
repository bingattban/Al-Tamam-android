"""Offline ELF interpreter-loader review from a trusted external CPython.

Strict little-endian ELF64 Linux profile; no candidate execution or deployment.
Does not establish transitive shared-library resolution or live runtime trust.
"""
import argparse
import hashlib
import hmac
import json
import os
from pathlib import Path
import stat
import struct

import pilot_host_dependency_review as dependency
import pilot_host_external_preflight as preflight
import pilot_host_installed_files as installed
import pilot_host_interpreter_entrypoints as interpreter
import pilot_host_native_mappings as mappings
import pilot_host_stdlib_review as stdlib
from pilot_host_wheelhouse_review import fingerprint, unique

FORMAT = 'altamam-pilot-loader-review-v1'
MAX_APPROVAL = 64 * 1024
ELF_HEADER = struct.Struct('<16sHHIQQQIHHHHHH')
PROGRAM_HEADER = struct.Struct('<IIQQQQQQ')
MACHINES = {62, 183}  # x86-64 and AArch64


def load_approval(data, digest, venv, stdlib_digest, binaries):
    if (type(data) is not bytes or not 0 < len(data) <= MAX_APPROVAL or
            not all(type(x) is str and mappings.HEX.fullmatch(x)
                    for x in (digest, stdlib_digest)) or
            not hmac.compare_digest(hashlib.sha256(data).hexdigest(), digest)):
        raise ValueError('loader approval digest rejected')
    doc = json.loads(data, object_pairs_hook=unique)
    if (type(doc) is not dict or set(doc) != {
            'format', 'venv', 'stdlib_sha256', 'binaries', 'loaders'} or
            doc['format'] != FORMAT or doc['venv'] != venv or
            doc['stdlib_sha256'] != stdlib_digest or dependency.canonical(doc) != data):
        raise ValueError('invalid loader approval or stdlib binding')
    entries, loaders = doc['binaries'], doc['loaders']
    if type(entries) is not dict or set(entries) != set(binaries) or type(loaders) is not dict:
        raise ValueError('invalid loader binary coverage')
    targets = set()
    for entry in entries.values():
        if (type(entry) is not dict or set(entry) != {'requested', 'resolved'} or
                not all(mappings.canonical_path(entry[k]) for k in ('requested', 'resolved')) or
                any(Path(entry[k]).is_relative_to(venv) for k in ('requested', 'resolved'))):
            raise ValueError('invalid loader path')
        targets.add(entry['resolved'])
    if set(loaders) != targets or targets.intersection(binaries):
        raise ValueError('invalid loader file coverage')
    for entry in loaders.values():
        if (type(entry) is not dict or set(entry) != {'size', 'sha256'} or
                type(entry['size']) is not int or not ELF_HEADER.size <= entry['size'] <= installed.MAX_FILE or
                type(entry['sha256']) is not str or not mappings.HEX.fullmatch(entry['sha256'])):
            raise ValueError('invalid loader file entry')
    return doc


def checked_read(fd, offset, count, size):
    if not 0 <= offset <= size or not 0 <= count <= size - offset:
        raise ValueError('ELF range outside file')
    data = os.pread(fd, count, offset)
    if len(data) != count:
        raise ValueError('truncated ELF file')
    return data


def inspect_elf(path, observed, *, require_interp):
    fd = os.open(path, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK | os.O_CLOEXEC)
    try:
        info = os.fstat(fd)
        if fingerprint(info) != observed or not stat.S_ISREG(info.st_mode):
            raise ValueError('ELF file identity changed')
        size = info.st_size
        header = ELF_HEADER.unpack(checked_read(fd, 0, ELF_HEADER.size, size))
        ident, kind, machine, version = header[:4]
        if (ident[:7] != b'\x7fELF\x02\x01\x01' or machine not in MACHINES or
                kind not in ((2, 3) if require_interp else (3,)) or version != 1 or
                header[8] != ELF_HEADER.size or header[9] != PROGRAM_HEADER.size or
                not 0 < header[10] <= 128 or header[5] < ELF_HEADER.size):
            raise ValueError('unsupported ELF header')
        table = checked_read(fd, header[5], header[10] * PROGRAM_HEADER.size, size)
        paths = []
        for ph in PROGRAM_HEADER.iter_unpack(table):
            if ph[0] != 3:  # PT_INTERP
                continue
            if not 2 <= ph[5] <= 1025:
                raise ValueError('invalid ELF interpreter length')
            raw = checked_read(fd, ph[2], ph[5], size)
            if raw[-1:] != b'\0' or b'\0' in raw[:-1]:
                raise ValueError('invalid ELF interpreter string')
            requested = raw[:-1].decode('ascii')
            if not mappings.canonical_path(requested):
                raise ValueError('invalid ELF interpreter path')
            paths.append(requested)
        if len(paths) != (1 if require_interp else 0):
            raise ValueError('unexpected ELF interpreter count')
        if (fingerprint(os.fstat(fd)) != observed or
                fingerprint(os.stat(path, follow_symlinks=False)) != observed):
            raise ValueError('ELF file changed during review')
        return machine, paths[0] if paths else None
    finally:
        os.close(fd)


def snapshot(doc):
    aliases, files = {}, {}
    for entry in doc['binaries'].values():
        requested, resolved = entry['requested'], entry['resolved']
        path = Path(requested)
        before = path.lstat()
        if (not (stat.S_ISLNK(before.st_mode) or stat.S_ISREG(before.st_mode)) or
                str(path.resolve(strict=True)) != resolved):
            raise ValueError('loader resolution mismatch')
        target = os.stat(resolved, follow_symlinks=False)
        if (not stat.S_ISREG(target.st_mode) or target.st_nlink != 1 or
                not target.st_mode & 0o111):
            raise ValueError('regular executable loader required')
        aliases[requested] = (fingerprint(before), resolved)
        files[resolved] = fingerprint(target)
    return aliases, files


def verify(*, venv, config_sha256, approval, expected_sha256, mappings_sha256,
           interpreter_approval, interpreter_sha256, stdlib_approval, stdlib_sha256,
           loader_approval, loader_sha256):
    if not mappings.canonical_path(venv):
        raise ValueError('canonical candidate venv required')
    prefix = Path(venv)
    if prefix != prefix.resolve(strict=True) or not prefix.is_dir():
        raise ValueError('canonical candidate venv required')
    preflight.external_context(prefix)
    approved = interpreter.load_approval(interpreter_approval, interpreter_sha256, venv,
                                         config_sha256, expected_sha256)
    doc = load_approval(loader_approval, loader_sha256, venv, stdlib_sha256, approved['files'])
    binary_snapshot = interpreter.snapshot(prefix, approved)
    observed = snapshot(doc)
    for path, entry in sorted(doc['loaders'].items()):
        installed.verify_file(path, entry, observed[1][path])
    for path, entry in sorted(approved['files'].items()):
        installed.verify_file(path, entry, binary_snapshot[2][path])
        machine, requested = inspect_elf(path, binary_snapshot[2][path], require_interp=True)
        expected = doc['binaries'][path]
        if requested != expected['requested']:
            raise ValueError('ELF interpreter path mismatch')
        loader_machine, _ = inspect_elf(expected['resolved'], observed[1][expected['resolved']],
                                        require_interp=False)
        if machine != loader_machine:
            raise ValueError('ELF loader architecture mismatch')
    if snapshot(doc) != observed or interpreter.snapshot(prefix, approved) != binary_snapshot:
        raise ValueError('loader or interpreter changed during review')
    count = stdlib.verify(venv=venv, config_sha256=config_sha256, approval=approval,
                          expected_sha256=expected_sha256, mappings_sha256=mappings_sha256,
                          interpreter_approval=interpreter_approval, interpreter_sha256=interpreter_sha256,
                          stdlib_approval=stdlib_approval, stdlib_sha256=stdlib_sha256)
    if snapshot(doc) != observed or interpreter.snapshot(prefix, approved) != binary_snapshot:
        raise ValueError('loader or interpreter changed during prior review')
    return count


def main(argv=None):
    parser = argparse.ArgumentParser(description='External ELF loader review; no deployment')
    for name in ('venv', 'config-sha256', 'approval', 'expected-sha256', 'mappings-sha256',
                 'interpreter-approval', 'interpreter-sha256', 'stdlib-approval', 'stdlib-sha256',
                 'loader-approval', 'loader-sha256'):
        parser.add_argument('--' + name, required=True)
    args = vars(parser.parse_args(argv))
    try:
        for name in ('approval', 'interpreter_approval', 'stdlib_approval', 'loader_approval'):
            args[name] = installed.read_manifest(args[name])
        verify(**args)
    except Exception:
        print('PILOT_LOADER_REVIEW_REJECTED')
        return 1
    print('PILOT_LOADER_REVIEW_MATCH; TRANSITIVE_LIBRARIES_AND_DEPLOYMENT_NOT_VERIFIED')
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
