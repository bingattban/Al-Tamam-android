"""Offline approved ELF dependency graph; not actual dynamic-loader resolution."""
import argparse
import hashlib
import hmac
import json
import os
from pathlib import Path
import stat

import pilot_host_dependency_review as dependency
import pilot_host_elf_direct_dependencies as direct
import pilot_host_external_preflight as preflight
import pilot_host_installed_files as installed
import pilot_host_interpreter_entrypoints as interpreter
import pilot_host_loader_review as loader
import pilot_host_native_mappings as mappings
from pilot_host_wheelhouse_review import fingerprint, unique

FORMAT = 'altamam-pilot-elf-library-graph-v1'
MAX_DOCUMENT = 1024 * 1024
MAX_NODES = 256
MAX_EDGES = 4096


def load_approval(data, digest, venv, direct_digest, roots, executable_paths, root_needed):
    if (type(data) is not bytes or not 0 < len(data) <= MAX_DOCUMENT or
            not all(type(x) is str and mappings.HEX.fullmatch(x)
                    for x in (digest, direct_digest)) or
            not hmac.compare_digest(hashlib.sha256(data).hexdigest(), digest)):
        raise ValueError('library graph approval digest rejected')
    doc = json.loads(data, object_pairs_hook=unique)
    if (type(doc) is not dict or
            set(doc) != {'format', 'venv', 'direct_sha256', 'files', 'edges'} or
            doc['format'] != FORMAT or doc['venv'] != venv or
            doc['direct_sha256'] != direct_digest or dependency.canonical(doc) != data):
        raise ValueError('invalid library graph approval or direct binding')
    files, edges = doc['files'], doc['edges']
    if type(files) is not dict or type(edges) is not dict or set(files).intersection(roots):
        raise ValueError('invalid library file inventory')
    nodes = set(roots) | set(files)
    if not 0 < len(nodes) <= MAX_NODES or set(edges) != nodes:
        raise ValueError('invalid library graph node coverage')
    for path, record in files.items():
        if (not mappings.canonical_path(path) or Path(path).is_relative_to(venv) or
                type(record) is not dict or set(record) != {'size', 'sha256'} or
                type(record['size']) is not int or
                not loader.ELF_HEADER.size <= record['size'] <= mappings.MAX_FILE or
                type(record['sha256']) is not str or not mappings.HEX.fullmatch(record['sha256'])):
            raise ValueError('invalid approved library file')
    if sum(r['size'] for r in files.values()) > mappings.MAX_TOTAL:
        raise ValueError('library file budget exceeded')
    total = 0
    for path, links in edges.items():
        if type(links) is not list or len(links) > 256:
            raise ValueError('invalid library graph edges')
        total += len(links)
        names = []
        for link in links:
            if (type(link) is not list or len(link) != 2 or
                    not direct.library_name(link[0]) or type(link[1]) is not str or
                    link[1] not in nodes or link[1] in executable_paths):
                raise ValueError('invalid library graph target')
            names.append(link[0])
        if len(set(names)) != len(names):
            raise ValueError('duplicate library graph name')
        if path in roots and names != root_needed[path]:
            raise ValueError('direct root dependency mismatch')
    if total > MAX_EDGES:
        raise ValueError('library graph edge budget exceeded')
    seen = set(roots)
    pending = list(roots)
    while pending:
        for _, target in edges[pending.pop()]:
            if target not in seen:
                seen.add(target)
                pending.append(target)
    if seen != nodes:
        raise ValueError('unreachable approved library')
    return doc


def snapshot(files):
    observed = {}
    for path in sorted(files):
        name = Path(path)
        if name != name.resolve(strict=True):
            raise ValueError('noncanonical library path')
        info = name.lstat()
        if not stat.S_ISREG(info.st_mode) or info.st_nlink != 1:
            raise ValueError('regular single-link library required')
        observed[path] = fingerprint(info)
    return observed


def machine(path, observed, *, executable):
    fd = os.open(path, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK | os.O_CLOEXEC)
    try:
        info = os.fstat(fd)
        if fingerprint(info) != observed or not stat.S_ISREG(info.st_mode):
            raise ValueError('ELF library identity changed')
        h = loader.ELF_HEADER.unpack(loader.checked_read(fd, 0, loader.ELF_HEADER.size, info.st_size))
        if (h[0][:7] != b'\x7fELF\x02\x01\x01' or
                h[1] not in ((2, 3) if executable else (3,)) or
                h[2] not in loader.MACHINES or h[3] != 1):
            raise ValueError('unsupported library ELF architecture or type')
        if (fingerprint(os.fstat(fd)) != observed or
                fingerprint(os.stat(path, follow_symlinks=False)) != observed):
            raise ValueError('ELF library identity changed')
        return h[2]
    finally:
        os.close(fd)


def inspect_graph(records, identities, edges, executable_paths):
    architectures = {}
    for path, record in sorted(records.items()):
        installed.verify_file(path, record, identities[path])
        architectures[path] = machine(path, identities[path], executable=path in executable_paths)
        if direct.inspect_needed(path, identities[path]) != [name for name, _ in edges[path]]:
            raise ValueError('library graph dependency mismatch')
    for source, links in edges.items():
        for _, target in links:
            if architectures[source] != architectures[target]:
                raise ValueError('library graph architecture mismatch')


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
    root_needed = direct.load_approval(prior['direct_approval'], prior['direct_sha256'],
                                       venv, prior['loader_sha256'], roots)
    graph = load_approval(graph_approval, graph_sha256, venv, prior['direct_sha256'],
                          roots, approved['files'], root_needed)
    binaries = interpreter.snapshot(prefix, approved)
    loader_files = loader.snapshot(loaders)
    libraries = snapshot(graph['files'])
    identities = {**binaries[2], **loader_files[1], **libraries}
    records = {**roots, **graph['files']}
    inspect_graph(records, identities, graph['edges'], approved['files'])

    def stable():
        if (interpreter.snapshot(prefix, approved) != binaries or
                loader.snapshot(loaders) != loader_files or snapshot(graph['files']) != libraries):
            raise ValueError('ELF graph changed during review')

    stable()
    count = direct.verify(**prior)
    stable()
    return count


def main(argv=None):
    parser = argparse.ArgumentParser(description='Offline approved ELF graph; no deployment')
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
        print('PILOT_ELF_LIBRARY_GRAPH_REJECTED')
        return 1
    print('PILOT_ELF_LIBRARY_GRAPH_MATCH; ACTUAL_LOADER_RESOLUTION_AND_DEPLOYMENT_NOT_VERIFIED')
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
