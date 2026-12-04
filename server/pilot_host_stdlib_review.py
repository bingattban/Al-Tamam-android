"""External exact inventory review of independently selected Python stdlib roots.

Requires a separately trusted reviewer and frozen paths. Does not discover the
candidate's actual import paths, execute it, or authorize deployment.
"""
import argparse
import hashlib
import hmac
import json
from pathlib import Path
import stat
import sys

import pilot_host_dependency_review as dependency
import pilot_host_external_preflight as preflight
import pilot_host_installed_files as installed
import pilot_host_interpreter_entrypoints as interpreter
import pilot_host_native_mappings as mappings
from pilot_host_wheelhouse_review import unique

FORMAT = 'altamam-pilot-stdlib-review-v1'
REQUIRED = ('os.py', 'site.py', 'encodings/__init__.py', 'importlib/__init__.py')


def overlaps(a, b):
    return a.is_relative_to(b) or b.is_relative_to(a)


def load_approval(data, digest, venv, interpreter_digest):
    if (type(data) is not bytes or not 0 < len(data) <= installed.MAX_MANIFEST or
            not all(type(x) is str and mappings.HEX.fullmatch(x)
                    for x in (digest, interpreter_digest)) or
            not hmac.compare_digest(hashlib.sha256(data).hexdigest(), digest)):
        raise ValueError('stdlib approval digest rejected')
    approved = json.loads(data, object_pairs_hook=unique)
    if (type(approved) is not dict or set(approved) != {
            'format', 'venv', 'interpreter_sha256', 'roots', 'directories', 'files'} or
            approved['format'] != FORMAT or approved['venv'] != venv or
            approved['interpreter_sha256'] != interpreter_digest or
            dependency.canonical(approved) != data):
        raise ValueError('invalid stdlib approval or interpreter binding')
    # Reuse the existing exact-inventory schema and resource-limit checks.
    # The independent stdlib approval above is checked before this adaptation;
    # the internally derived digest is only for schema validation.
    adapted = dict(format=installed.FORMAT, mappings_sha256=interpreter_digest,
                   roots=approved['roots'], directories=approved['directories'],
                   files=approved['files'])
    canonical = dependency.canonical(adapted)
    installed.load_approval(canonical, hashlib.sha256(canonical).hexdigest(),
                            interpreter_digest)
    prefix = Path(venv)
    version = f'python{sys.version_info.major}.{sys.version_info.minor}'
    for root in approved['roots']:
        path = Path(root)
        if path.name != version or overlaps(path, prefix):
            raise ValueError('invalid or overlapping stdlib root')
    if not any(all(str(Path(root) / name) in approved['files'] for name in REQUIRED)
               for root in approved['roots']):
        raise ValueError('missing required standard library files')
    return approved


def snapshot(approved):
    observed = installed.inventory(approved['roots'])
    dirs = {name for name, info in observed.items() if stat.S_ISDIR(info[2])}
    if dirs != set(approved['directories']) or set(observed) - dirs != set(approved['files']):
        raise ValueError('stdlib inventory mismatch')
    return observed


def verify(*, venv, config_sha256, approval, expected_sha256, mappings_sha256,
           interpreter_approval, interpreter_sha256, stdlib_approval, stdlib_sha256):
    if not mappings.canonical_path(venv):
        raise ValueError('canonical candidate venv required')
    prefix = Path(venv)
    if prefix != prefix.resolve(strict=True) or not prefix.is_dir():
        raise ValueError('canonical candidate venv required')
    preflight.external_context(prefix)
    approved = load_approval(stdlib_approval, stdlib_sha256, venv, interpreter_sha256)
    observed = snapshot(approved)
    for path, expected in sorted(approved['files'].items()):
        installed.verify_file(path, expected, observed[path])
    if snapshot(approved) != observed:
        raise ValueError('stdlib inventory changed during review')
    count = interpreter.verify(venv=venv, config_sha256=config_sha256, approval=approval,
                               expected_sha256=expected_sha256, mappings_sha256=mappings_sha256,
                               interpreter_approval=interpreter_approval,
                               interpreter_sha256=interpreter_sha256)
    if snapshot(approved) != observed:
        raise ValueError('stdlib inventory changed during interpreter review')
    return count


def main(argv=None):
    parser = argparse.ArgumentParser(description='External standard library inventory; no deployment')
    for name in ('venv', 'config-sha256', 'approval', 'expected-sha256', 'mappings-sha256',
                 'interpreter-approval', 'interpreter-sha256', 'stdlib-approval', 'stdlib-sha256'):
        parser.add_argument('--' + name, required=True)
    args = parser.parse_args(argv)
    try:
        verify(venv=args.venv, config_sha256=args.config_sha256,
               approval=installed.read_manifest(args.approval),
               expected_sha256=args.expected_sha256, mappings_sha256=args.mappings_sha256,
               interpreter_approval=installed.read_manifest(args.interpreter_approval),
               interpreter_sha256=args.interpreter_sha256,
               stdlib_approval=installed.read_manifest(args.stdlib_approval),
               stdlib_sha256=args.stdlib_sha256)
    except Exception:
        print('PILOT_STDLIB_REVIEW_REJECTED')
        return 1
    print('PILOT_STDLIB_REVIEW_MATCH; IMPORT_PATH_LOADER_AND_DEPLOYMENT_NOT_VERIFIED')
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
