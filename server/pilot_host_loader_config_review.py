"""Strict offline glibc configuration input review; not loader resolution."""
import argparse
import hashlib
import hmac
import json
import os
from pathlib import Path
import re
import stat

import pilot_host_dependency_review as dependency
import pilot_host_elf_soname_review as soname
import pilot_host_external_preflight as preflight
import pilot_host_installed_files as installed
import pilot_host_native_mappings as mappings
from pilot_host_wheelhouse_review import fingerprint, unique

FORMAT = 'altamam-pilot-loader-config-v1'
MAX_APPROVAL = 256 * 1024
MAX_CONF = 64 * 1024
MAX_CACHE = 32 * 1024 * 1024
MAX_FRAGMENTS = 128
FRAGMENT = re.compile(r'ld\.so\.conf\.d/[A-Za-z0-9_.-]{1,120}\.conf\Z')
DIRECTORY = re.compile(r'/[A-Za-z0-9_+./-]{1,1023}\Z')
INCLUDE = 'include /etc/ld.so.conf.d/*.conf'


def load_approval(data, digest, venv, graph_digest):
    if (type(data) is not bytes or not 0 < len(data) <= MAX_APPROVAL or
            not all(type(x) is str and mappings.HEX.fullmatch(x)
                    for x in (digest, graph_digest)) or
            not hmac.compare_digest(hashlib.sha256(data).hexdigest(), digest)):
        raise ValueError('loader config approval digest rejected')
    doc = json.loads(data, object_pairs_hook=unique)
    if (type(doc) is not dict or
            set(doc) != {'format', 'venv', 'graph_sha256', 'files', 'directories'} or
            doc['format'] != FORMAT or doc['venv'] != venv or
            doc['graph_sha256'] != graph_digest or dependency.canonical(doc) != data):
        raise ValueError('invalid loader config approval or graph binding')
    files, directories = doc['files'], doc['directories']
    if (type(files) is not dict or not {'ld.so.conf', 'ld.so.cache'} <= set(files) or
            len(files) > MAX_FRAGMENTS + 2):
        raise ValueError('invalid loader config file coverage')
    for path, entry in files.items():
        if (path not in ('ld.so.conf', 'ld.so.cache') and not FRAGMENT.fullmatch(path)):
            raise ValueError('invalid loader config path')
        limit = MAX_CACHE if path == 'ld.so.cache' else MAX_CONF
        if (type(entry) is not dict or set(entry) != {'size', 'sha256'} or
                type(entry['size']) is not int or not 0 <= entry['size'] <= limit or
                (path == 'ld.so.cache' and entry['size'] == 0) or
                type(entry['sha256']) is not str or not mappings.HEX.fullmatch(entry['sha256'])):
            raise ValueError('invalid loader config file entry')
    if type(directories) is not dict or len(directories) > 256:
        raise ValueError('invalid loader search directory inventory')
    for path, resolved in directories.items():
        if (not mappings.canonical_path(path) or not DIRECTORY.fullmatch(path) or
                not mappings.canonical_path(resolved) or
                Path(path).is_relative_to(venv) or Path(resolved).is_relative_to(venv)):
            raise ValueError('invalid loader search directory')
    return doc


def config_snapshot(etc, files):
    if etc != etc.resolve(strict=True) or not etc.is_dir():
        raise ValueError('canonical configuration root required')
    preload = etc / 'ld.so.preload'
    try:
        preload.lstat()
    except FileNotFoundError:
        pass
    else:
        raise ValueError('system preload file present')
    directory = etc / 'ld.so.conf.d'
    if directory != directory.resolve(strict=True) or not directory.is_dir():
        raise ValueError('canonical configuration fragment directory required')
    actual = {'ld.so.conf', 'ld.so.cache'}
    with os.scandir(directory) as entries:
        for entry in entries:
            path = 'ld.so.conf.d/' + entry.name
            if not FRAGMENT.fullmatch(path) or len(actual) >= MAX_FRAGMENTS + 2:
                raise ValueError('unsupported configuration fragment inventory')
            actual.add(path)
    if actual != set(files):
        raise ValueError('loader configuration inventory mismatch')
    observed = {}
    for path in sorted(actual):
        target = etc / path
        info = target.lstat()
        if (target != target.resolve(strict=True) or not stat.S_ISREG(info.st_mode) or
                info.st_nlink != 1 or info.st_mode & 0o022):
            raise ValueError('unsafe loader configuration file')
        observed[path] = fingerprint(info)
    return fingerprint(directory.stat()), observed


def read_conf(path, expected, identity):
    fd = os.open(path, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK | os.O_CLOEXEC)
    try:
        info = os.fstat(fd)
        if (fingerprint(info) != identity or not stat.S_ISREG(info.st_mode) or
                info.st_size != expected['size'] or info.st_size > MAX_CONF):
            raise ValueError('configuration identity mismatch')
        with os.fdopen(fd, 'rb', closefd=False) as stream:
            data = stream.read(MAX_CONF + 1)
        if (len(data) != expected['size'] or
                not hmac.compare_digest(hashlib.sha256(data).hexdigest(), expected['sha256']) or
                fingerprint(os.fstat(fd)) != identity or
                fingerprint(path.lstat()) != identity):
            raise ValueError('configuration content changed or digest mismatch')
        return data
    finally:
        os.close(fd)


def parse_config(data, *, root):
    text = data.decode('ascii')
    if any(ord(c) < 32 and c not in '\t\n' or ord(c) == 127 for c in text):
        raise ValueError('unsupported configuration characters')
    paths, includes = [], 0
    for line in text.split('\n'):
        line = line.split('#', 1)[0].strip()
        if not line:
            continue
        if root and line == INCLUDE:
            includes += 1
        elif mappings.canonical_path(line) and DIRECTORY.fullmatch(line):
            paths.append(line)
        else:
            raise ValueError('unsupported loader configuration directive')
    if includes != int(root):
        raise ValueError('expected exact root include directive')
    return paths


def directory_snapshot(directories):
    result = {}
    for name, expected in sorted(directories.items()):
        path = Path(name)
        if str(path.resolve(strict=True)) != expected:
            raise ValueError('loader search directory resolution mismatch')
        info = Path(expected).lstat()
        if not stat.S_ISDIR(info.st_mode) or info.st_mode & 0o022:
            raise ValueError('unsafe loader search directory')
        result[name] = (fingerprint(path.lstat()), fingerprint(info))
    return result


def inspect_config(etc, doc, observed):
    files = doc['files']
    installed.verify_file(etc / 'ld.so.cache', files['ld.so.cache'],
                          observed[1]['ld.so.cache'])
    paths = []
    for path in sorted(set(files) - {'ld.so.cache'}):
        data = read_conf(etc / path, files[path], observed[1][path])
        paths.extend(parse_config(data, root=path == 'ld.so.conf'))
    if set(paths) != set(doc['directories']):
        raise ValueError('loader search directory coverage mismatch')
    return directory_snapshot(doc['directories'])


def verify(*, config_review_approval, config_review_sha256, **prior):
    venv = prior['venv']
    if not mappings.canonical_path(venv):
        raise ValueError('canonical candidate venv required')
    prefix = Path(venv)
    if prefix != prefix.resolve(strict=True) or not prefix.is_dir():
        raise ValueError('canonical candidate venv required')
    preflight.external_context(prefix)
    if any(name.startswith('LD_') or name == 'GLIBC_TUNABLES' for name in os.environ):
        raise ValueError('reviewer loader environment overrides present')
    doc = load_approval(config_review_approval, config_review_sha256, venv,
                        prior['graph_sha256'])
    etc = Path('/etc')
    observed = config_snapshot(etc, doc['files'])
    directories = inspect_config(etc, doc, observed)

    def stable():
        if (config_snapshot(etc, doc['files']) != observed or
                directory_snapshot(doc['directories']) != directories):
            raise ValueError('loader configuration changed during review')

    stable()
    count = soname.verify(**prior)
    stable()
    return count


def main(argv=None):
    parser = argparse.ArgumentParser(description='Offline glibc configuration review; no deployment')
    for name in ('venv', 'config-sha256', 'approval', 'expected-sha256', 'mappings-sha256',
                 'interpreter-approval', 'interpreter-sha256', 'stdlib-approval', 'stdlib-sha256',
                 'loader-approval', 'loader-sha256', 'direct-approval', 'direct-sha256',
                 'graph-approval', 'graph-sha256', 'config-review-approval', 'config-review-sha256'):
        parser.add_argument('--' + name, required=True)
    args = vars(parser.parse_args(argv))
    try:
        for name in ('approval', 'interpreter_approval', 'stdlib_approval', 'loader_approval',
                     'direct_approval', 'graph_approval', 'config_review_approval'):
            args[name] = installed.read_manifest(args[name])
        verify(**args)
    except Exception:
        print('PILOT_LOADER_CONFIG_REJECTED')
        return 1
    print('PILOT_LOADER_CONFIG_MATCH; CACHE_RESOLUTION_AND_DEPLOYMENT_NOT_VERIFIED')
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
