"""Offline ELF SONAME binding; does not emulate or execute the dynamic loader."""
import argparse
import os
from pathlib import Path
import stat

import pilot_host_elf_direct_dependencies as direct
import pilot_host_elf_library_graph as graph
import pilot_host_external_preflight as preflight
import pilot_host_installed_files as installed
import pilot_host_interpreter_entrypoints as interpreter
import pilot_host_loader_review as loader
import pilot_host_native_mappings as mappings
from pilot_host_wheelhouse_review import fingerprint

DYNAMIC = direct.DYNAMIC
MAX_TABLE = direct.MAX_TABLE
library_name = direct.library_name


def inspect_identity(path, observed):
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
        offsets, strings, soname = [], {}, None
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
            if tag == 14:  # DT_SONAME
                if soname is not None:
                    raise ValueError('duplicate ELF SONAME')
                soname = value
            if tag in (5, 10):
                if tag in strings:
                    raise ValueError('duplicate dynamic string table descriptor')
                strings[tag] = value
        if not ended:
            raise ValueError('unterminated dynamic table')
        names = []
        if offsets or strings or soname is not None:
            if set(strings) != {5, 10} or not 0 < strings[10] <= MAX_TABLE:
                raise ValueError('invalid dynamic string table')
            table = read(mapped(strings[5], strings[10]), strings[10])
            if table[:1] != b'\0' or table[-1:] != b'\0':
                raise ValueError('invalid dynamic string boundaries')
            for index in offsets + ([] if soname is None else [soname]):
                if not 0 < index < len(table):
                    raise ValueError('invalid library name offset')
                end = table.find(b'\0', index, min(len(table), index + 256))
                if end < 0:
                    raise ValueError('unterminated library name')
                name = table[index:end].decode('ascii')
                if not library_name(name):
                    raise ValueError('unsupported or repeated library name')
                names.append(name)
            if soname is not None:
                soname = names.pop()
            if len(set(names)) != len(names):
                raise ValueError('repeated library name')
        if (fingerprint(os.fstat(fd)) != observed or
                fingerprint(os.stat(path, follow_symlinks=False)) != observed):
            raise ValueError('ELF identity changed during review')
        return names, soname
    finally:
        os.close(fd)



def inspect_bindings(records, identities, edges, executable_paths):
    sonames = {}
    for path, record in sorted(records.items()):
        installed.verify_file(path, record, identities[path])
        needed, name = inspect_identity(path, identities[path])
        if needed != [label for label, _ in edges[path]]:
            raise ValueError('ELF identity dependency mismatch')
        if path in executable_paths:
            if name is not None:
                raise ValueError('unexpected interpreter SONAME')
        else:
            if name is None:
                raise ValueError('missing library SONAME')
            if name in sonames:
                raise ValueError('ambiguous library SONAME')
            sonames[name] = path
    for links in edges.values():
        for label, target in links:
            if sonames.get(label) != target:
                raise ValueError('ELF SONAME target mismatch')


def verify(*, graph_approval, graph_sha256, **prior):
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
    roots = {**approved['files'], **loaders['loaders']}
    needed = direct.load_approval(prior['direct_approval'], prior['direct_sha256'],
                                  venv, prior['loader_sha256'], roots)
    doc = graph.load_approval(graph_approval, graph_sha256, venv, prior['direct_sha256'],
                              roots, approved['files'], needed)
    binaries = interpreter.snapshot(prefix, approved)
    loader_files = loader.snapshot(loaders)
    libraries = graph.snapshot(doc['files'])
    records = {**roots, **doc['files']}
    identities = {**binaries[2], **loader_files[1], **libraries}
    inspect_bindings(records, identities, doc['edges'], approved['files'])

    def stable():
        if (interpreter.snapshot(prefix, approved) != binaries or
                loader.snapshot(loaders) != loader_files or graph.snapshot(doc['files']) != libraries):
            raise ValueError('ELF SONAME inventory changed during review')

    stable()
    count = graph.verify(graph_approval=graph_approval, graph_sha256=graph_sha256, **prior)
    stable()
    return count


def main(argv=None):
    parser = argparse.ArgumentParser(description='Offline ELF SONAME review; no deployment')
    for name in ('venv', 'config-sha256', 'approval', 'expected-sha256', 'mappings-sha256',
                 'interpreter-approval', 'interpreter-sha256', 'stdlib-approval', 'stdlib-sha256',
                 'loader-approval', 'loader-sha256', 'direct-approval', 'direct-sha256',
                 'graph-approval', 'graph-sha256'):
        parser.add_argument('--' + name, required=True)
    args = vars(parser.parse_args(argv))
    try:
        for name in ('approval', 'interpreter_approval', 'stdlib_approval', 'loader_approval',
                     'direct_approval', 'graph_approval'):
            args[name] = installed.read_manifest(args[name])
        verify(**args)
    except Exception:
        print('PILOT_ELF_SONAME_REJECTED')
        return 1
    print('PILOT_ELF_SONAME_MATCH; ACTUAL_LOADER_RESOLUTION_AND_DEPLOYMENT_NOT_VERIFIED')
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
