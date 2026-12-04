"""Review candidate interpreter entrypoints without launching the candidate.

Only a point-in-time disk measurement in a protected Linux environment.
No proof of loader, standard library, runtime memory or deployment trust.
"""
import argparse
import hashlib
import hmac
import json
import os
from pathlib import Path
import stat
import sys

import pilot_host_dependency_review as dependency
import pilot_host_external_preflight as preflight
import pilot_host_installed_files as installed
import pilot_host_native_mappings as mappings
from pilot_host_wheelhouse_review import fingerprint, unique

FORMAT = 'altamam-pilot-interpreter-entrypoints-v1'
MAX_APPROVAL = 64 * 1024


def entrypoint_names():
    return {'python', 'python3', f'python3.{sys.version_info.minor}'}


def load_approval(data, digest, venv, config_digest, installed_digest):
    if (type(data) is not bytes or not 0 < len(data) <= MAX_APPROVAL or
            not all(type(x) is str and mappings.HEX.fullmatch(x)
                    for x in (digest, config_digest, installed_digest)) or
            not hmac.compare_digest(hashlib.sha256(data).hexdigest(), digest)):
        raise ValueError('interpreter approval digest rejected')
    approved = json.loads(data, object_pairs_hook=unique)
    if (type(approved) is not dict or set(approved) != {
            'format', 'venv', 'config_sha256', 'installed_sha256', 'entrypoints', 'files'} or
            approved['format'] != FORMAT or approved['venv'] != venv or
            approved['config_sha256'] != config_digest or
            approved['installed_sha256'] != installed_digest or
            dependency.canonical(approved) != data):
        raise ValueError('invalid interpreter approval or prior binding')
    entries, files = approved['entrypoints'], approved['files']
    if type(entries) is not dict or set(entries) != entrypoint_names() or type(files) is not dict:
        raise ValueError('invalid interpreter entrypoints')
    paths = set()
    for name, entry in entries.items():
        if (type(entry) is not dict or set(entry) != {'link', 'resolved'} or
                not mappings.canonical_path(entry['resolved'])):
            raise ValueError('invalid interpreter entrypoint')
        link = entry['link']
        if link is None:
            if entry['resolved'] != str(Path(venv) / 'bin' / name):
                raise ValueError('invalid regular interpreter path')
        elif (type(link) is not str or not 0 < len(link) <= 1024 or
                any(ord(c) < 32 or ord(c) == 127 for c in link)):
            raise ValueError('invalid interpreter link text')
        paths.add(entry['resolved'])
    if set(files) != paths:
        raise ValueError('invalid interpreter file coverage')
    for entry in files.values():
        if (type(entry) is not dict or set(entry) != {'size', 'sha256'} or
                type(entry['size']) is not int or not 4 <= entry['size'] <= installed.MAX_FILE or
                type(entry['sha256']) is not str or not mappings.HEX.fullmatch(entry['sha256'])):
            raise ValueError('invalid interpreter file entry')
    return approved


def snapshot(prefix, approved):
    directory = prefix / 'bin'
    if directory != directory.resolve(strict=True) or not directory.is_dir():
        raise ValueError('canonical candidate bin required')
    entries = {}
    files = {}
    for name, expected in sorted(approved['entrypoints'].items()):
        path = directory / name
        info = path.lstat()
        if stat.S_ISLNK(info.st_mode):
            link = os.readlink(path)
        elif stat.S_ISREG(info.st_mode):
            link = None
        else:
            raise ValueError('invalid interpreter entrypoint type')
        resolved = str(path.resolve(strict=True))
        if link != expected['link'] or resolved != expected['resolved']:
            raise ValueError('interpreter entrypoint mismatch')
        target = os.stat(resolved, follow_symlinks=False)
        if (not stat.S_ISREG(target.st_mode) or target.st_nlink != 1 or
                not target.st_mode & 0o111):
            raise ValueError('regular executable interpreter required')
        value = fingerprint(target)
        if resolved in files and files[resolved] != value:
            raise ValueError('interpreter file changed during snapshot')
        entries[name] = (fingerprint(info), link, resolved)
        files[resolved] = value
    return fingerprint(directory.stat()), entries, files


def verify(*, venv, config_sha256, approval, expected_sha256, mappings_sha256,
           interpreter_approval, interpreter_sha256):
    if not mappings.canonical_path(venv):
        raise ValueError('canonical candidate venv required')
    prefix = Path(venv)
    if prefix != prefix.resolve(strict=True) or not prefix.is_dir():
        raise ValueError('canonical candidate venv required')
    preflight.external_context(prefix)
    if sys.version_info.major != 3:
        raise ValueError('Python 3 reviewer required')
    approved = load_approval(interpreter_approval, interpreter_sha256, venv,
                             config_sha256, expected_sha256)
    observed = snapshot(prefix, approved)
    for path, expected in sorted(approved['files'].items()):
        installed.verify_file(path, expected, observed[2][path])
    if snapshot(prefix, approved) != observed:
        raise ValueError('interpreter inventory changed during review')
    count = preflight.verify(venv=venv, config_sha256=config_sha256, approval=approval,
                             expected_sha256=expected_sha256, mappings_sha256=mappings_sha256)
    if snapshot(prefix, approved) != observed:
        raise ValueError('interpreter inventory changed during preflight')
    return count


def main(argv=None):
    parser = argparse.ArgumentParser(description='External interpreter file review; no deployment')
    for name in ('venv', 'config-sha256', 'approval', 'expected-sha256', 'mappings-sha256',
                 'interpreter-approval', 'interpreter-sha256'):
        parser.add_argument('--' + name, required=True)
    args = parser.parse_args(argv)
    try:
        verify(venv=args.venv, config_sha256=args.config_sha256,
               approval=installed.read_manifest(args.approval),
               expected_sha256=args.expected_sha256, mappings_sha256=args.mappings_sha256,
               interpreter_approval=installed.read_manifest(args.interpreter_approval),
               interpreter_sha256=args.interpreter_sha256)
    except Exception:
        print('PILOT_INTERPRETER_ENTRYPOINTS_REJECTED')
        return 1
    print('PILOT_INTERPRETER_ENTRYPOINTS_MATCH; LOADER_STDLIB_AND_DEPLOYMENT_NOT_VERIFIED')
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
