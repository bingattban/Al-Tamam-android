"""Bounded offline DT_NEEDED inventory, not a dynamic linker or deployment gate."""
import argparse
import hashlib
import hmac
import json
import os
import re
import stat
import struct
from pathlib import Path

import pilot_host_dependency_review as dependency
import pilot_host_installed_files as installed
import pilot_host_interpreter_entrypoints as interpreter
import pilot_host_loader_review as loader
import pilot_host_native_mappings as mappings
import pilot_host_external_preflight as preflight
from pilot_host_wheelhouse_review import fingerprint, unique

FORMAT = 'altamam-pilot-elf-direct-dependencies-v1'
DYNAMIC = struct.Struct('<qQ')
NAME = re.compile(r'[A-Za-z0-9_+.-]{1,255}\Z')
MAX_TABLE = 1024 * 1024


def library_name(value):
    return type(value) is str and NAME.fullmatch(value) and value not in ('.', '..')


def load_approval(data, digest, venv, loader_digest, paths):
    if (type(data) is not bytes or not 0 < len(data) <= loader.MAX_APPROVAL or
            not all(type(x) is str and mappings.HEX.fullmatch(x) for x in (digest, loader_digest)) or
            not hmac.compare_digest(hashlib.sha256(data).hexdigest(), digest)):
        raise ValueError('direct dependency approval digest rejected')
    doc = json.loads(data, object_pairs_hook=unique)
    if (type(doc) is not dict or set(doc) != {'format', 'venv', 'loader_sha256', 'needed'} or
            doc['format'] != FORMAT or doc['venv'] != venv or doc['loader_sha256'] != loader_digest or
            dependency.canonical(doc) != data):
        raise ValueError('invalid direct dependency approval or loader binding')
    needed = doc['needed']
    if type(needed) is not dict or set(needed) != set(paths):
        raise ValueError('invalid direct dependency file coverage')
    for names in needed.values():
        if (type(names) is not list or len(names) > 256 or
                not all(library_name(n) for n in names) or len(set(names)) != len(names)):
            raise ValueError('invalid approved library names')
    return needed


def inspect_needed(path, observed):
    fd = os.open(path, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK | os.O_CLOEXEC)
    try:
        info = os.fstat(fd)
        if fingerprint(info) != observed or not stat.S_ISREG(info.st_mode):
            raise ValueError('ELF identity changed')
        size = info.st_size
        read = lambda offset, count: loader.checked_read(fd, offset, count, size)
        h = loader.ELF_HEADER.unpack(read(0, loader.ELF_HEADER.size))
        if (h[0][:7] != b'\x7fELF\x02\x01\x01' or h[1] not in (2, 3) or
                h[2] not in loader.MACHINES or h[3] != 1 or
                h[8] != loader.ELF_HEADER.size or h[9] != loader.PROGRAM_HEADER.size or
                not 0 < h[10] <= 128 or h[5] < loader.ELF_HEADER.size):
            raise ValueError('unsupported ELF header')
        headers = list(loader.PROGRAM_HEADER.iter_unpack(read(h[5], h[9] * h[10])))
        segments = []
        dynamic = []
        for kind, flags, offset, addr, physical, filesz, memsz, align in headers:
            if kind not in (1, 2):
                continue
            if filesz > memsz or offset > size or filesz > size - offset or addr + memsz > 2**64:
                raise ValueError('invalid ELF segment')
            if kind == 1:
                segments.append((addr, filesz, offset))
            else:
                dynamic.append((addr, filesz, offset))

        def mapped(addr, count):
            matches = [offset + addr - start for start, length, offset in segments
                       if start <= addr and addr - start <= length and
                       count <= length - (addr - start)]
            if len(matches) != 1:
                raise ValueError('ambiguous or missing file-backed ELF mapping')
            return matches[0]

        if len(dynamic) != 1:
            raise ValueError('expected one PT_DYNAMIC segment')
        addr, length, offset = dynamic[0]
        if (not DYNAMIC.size <= length <= MAX_TABLE or length % DYNAMIC.size or
                mapped(addr, length) != offset):
            raise ValueError('invalid dynamic table')
        offsets, strings = [], {}
        ended = False
        for tag, value in DYNAMIC.iter_unpack(read(offset, length)):
            if tag == 0:
                ended = True
                break
            if tag in (15, 29, 0x7fffffff, 0x7ffffffd, 0x6ffffefb, 0x6ffffefc):
                raise ValueError('unsupported dynamic search or auxiliary directive')
            if tag == 1:
                offsets.append(value)
                if len(offsets) > 256:
                    raise ValueError('too many direct dependencies')
            if tag in (5, 10):
                if tag in strings:
                    raise ValueError('duplicate dynamic string table descriptor')
                strings[tag] = value
        if not ended:
            raise ValueError('unterminated dynamic table')
        names = []
        if offsets or strings:
            if set(strings) != {5, 10} or not 0 < strings[10] <= MAX_TABLE:
                raise ValueError('invalid dynamic string table')
            table = read(mapped(strings[5], strings[10]), strings[10])
            if table[:1] != b'\0' or table[-1:] != b'\0':
                raise ValueError('invalid dynamic string boundaries')
            for index in offsets:
                if not 0 < index < len(table):
                    raise ValueError('invalid library name offset')
                end = table.find(b'\0', index, min(len(table), index + 256))
                if end < 0:
                    raise ValueError('unterminated library name')
                name = table[index:end].decode('ascii')
                if not library_name(name) or name in names:
                    raise ValueError('unsupported or repeated library name')
                names.append(name)
        if (fingerprint(os.fstat(fd)) != observed or
                fingerprint(os.stat(path, follow_symlinks=False)) != observed):
            raise ValueError('ELF identity changed during review')
        return names
    finally:
        os.close(fd)


def verify(*, direct_approval, direct_sha256, **prior):
    venv = prior['venv']
    if not mappings.canonical_path(venv):
        raise ValueError('canonical candidate venv required')
    prefix = Path(venv)
    if prefix != prefix.resolve(strict=True) or not prefix.is_dir():
        raise ValueError('canonical candidate venv required')
    preflight.external_context(prefix)
    approved = interpreter.load_approval(prior['interpreter_approval'], prior['interpreter_sha256'],
                                         venv, prior['config_sha256'], prior['expected_sha256'])
    loaders = loader.load_approval(prior['loader_approval'], prior['loader_sha256'], venv,
                                   prior['stdlib_sha256'], approved['files'])
    records = {**approved['files'], **loaders['loaders']}
    expected = load_approval(direct_approval, direct_sha256, venv, prior['loader_sha256'], records)
    binaries = interpreter.snapshot(prefix, approved)
    observed = loader.snapshot(loaders)
    identities = {**binaries[2], **observed[1]}
    for path, record in sorted(records.items()):
        installed.verify_file(path, record, identities[path])
        if inspect_needed(path, identities[path]) != expected[path]:
            raise ValueError('direct ELF dependency inventory mismatch')
    def stable():
        if interpreter.snapshot(prefix, approved) != binaries or loader.snapshot(loaders) != observed:
            raise ValueError('ELF inventory changed during review')
    stable()
    count = loader.verify(**prior)
    stable()
    return count


def main(argv=None):
    parser = argparse.ArgumentParser(description='Offline direct ELF dependency review; no deployment')
    for name in ('venv', 'config-sha256', 'approval', 'expected-sha256', 'mappings-sha256',
                 'interpreter-approval', 'interpreter-sha256', 'stdlib-approval', 'stdlib-sha256',
                 'loader-approval', 'loader-sha256', 'direct-approval', 'direct-sha256'):
        parser.add_argument('--' + name, required=True)
    args = vars(parser.parse_args(argv))
    try:
        for name in ('approval', 'interpreter_approval', 'stdlib_approval', 'loader_approval',
                     'direct_approval'):
            args[name] = installed.read_manifest(args[name])
        verify(**args)
    except Exception:
        print('PILOT_ELF_DIRECT_DEPENDENCIES_REJECTED')
        return 1
    print('PILOT_ELF_DIRECT_DEPENDENCIES_MATCH; RESOLUTION_TRANSITIVE_LIBRARIES_AND_DEPLOYMENT_NOT_VERIFIED')
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
