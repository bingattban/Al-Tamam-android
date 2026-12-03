"""Offline preflight of a candidate venv from a separate trusted CPython.
Strict profile: no site-packages startup hooks. Does not start the candidate
interpreter, install dependencies, contact services or authorize deployment.
"""
import argparse
import hashlib
import hmac
import os
from pathlib import Path
import stat
import sys

import pilot_host_installed_files as installed
import pilot_host_native_mappings as mappings


def external_context(prefix):
    if (sys.platform != 'linux' or sys.implementation.name != 'cpython' or
            not sys.flags.isolated or not sys.flags.no_site or not sys.dont_write_bytecode):
        raise ValueError('trusted external Linux CPython with -I -S -B required')
    for name in (sys.executable, sys.prefix, sys.base_prefix, *sys.path):
        path = Path(name)
        if (not path.is_absolute() or path.is_relative_to(prefix) or
                path.resolve().is_relative_to(prefix)):
            raise ValueError('reviewer path overlaps candidate environment')


def candidate_roots(prefix):
    version = f'python{sys.version_info.major}.{sys.version_info.minor}'
    roots = set()
    for lib in ('lib', 'lib64'):
        path = prefix / lib / version / 'site-packages'
        if not path.exists() and not path.is_symlink():
            continue
        resolved = path.resolve(strict=True)
        if not resolved.is_dir() or not resolved.is_relative_to(prefix):
            raise ValueError('invalid candidate site-packages directory')
        roots.add(str(resolved))
    if not roots:
        raise ValueError('missing candidate site-packages')
    return sorted(roots)


def verify_config(prefix, expected):
    if not isinstance(expected, str) or not mappings.HEX.fullmatch(expected):
        raise ValueError('invalid configuration digest')
    data = installed.read_manifest(str(prefix / 'pyvenv.cfg'))
    if len(data) > 65536 or not hmac.compare_digest(hashlib.sha256(data).hexdigest(), expected):
        raise ValueError('candidate configuration digest mismatch')
    settings = []
    for line in data.decode('utf-8').splitlines():
        key, separator, value = line.partition('=')
        if key.strip().lower() == 'include-system-site-packages':
            if not separator:
                raise ValueError('invalid candidate configuration')
            settings.append(value.strip().lower())
    if settings != ['false']:
        raise ValueError('system site packages must be disabled')


def verify(*, venv, config_sha256, approval, expected_sha256, mappings_sha256):
    if not mappings.canonical_path(venv):
        raise ValueError('canonical candidate venv required')
    prefix = Path(venv)
    if prefix != prefix.resolve(strict=True) or not prefix.is_dir():
        raise ValueError('canonical candidate venv required')
    external_context(prefix)
    verify_config(prefix, config_sha256)
    approved = installed.load_approval(approval, expected_sha256, mappings_sha256)
    roots = candidate_roots(prefix)
    if roots != approved['roots']:
        raise ValueError('candidate roots differ from approved inventory')
    observed = installed.inventory(roots)
    dirs = {name for name, info in observed.items() if stat.S_ISDIR(info[2])}
    files = set(observed) - dirs
    if dirs != set(approved['directories']) or files != set(approved['files']):
        raise ValueError('candidate inventory mismatch')
    # Strict profile: reject even independently pinned startup hook files.
    # Ordinary packages may still be imported later by the candidate runtime.
    for name in observed:
        path = Path(name)
        if str(path.parent) in roots:
            entry = path.name
            if (entry.endswith('.pth') or entry in ('sitecustomize', 'usercustomize') or
                    entry.startswith(('sitecustomize.', 'usercustomize.'))):
                raise ValueError('candidate site startup hook rejected')
    for name in sorted(files):
        installed.verify_file(name, approved['files'][name], observed[name])
    verify_config(prefix, config_sha256)
    if candidate_roots(prefix) != roots or installed.inventory(roots) != observed:
        raise ValueError('candidate inventory changed during preflight')
    return len(files)


def main(argv=None):
    parser = argparse.ArgumentParser(description='External venv preflight; no deployment')
    for name in ('venv', 'config-sha256', 'approval', 'expected-sha256', 'mappings-sha256'):
        parser.add_argument('--' + name, required=True)
    args = parser.parse_args(argv)
    try:
        verify(venv=args.venv, config_sha256=args.config_sha256,
               approval=installed.read_manifest(args.approval),
               expected_sha256=args.expected_sha256, mappings_sha256=args.mappings_sha256)
    except Exception:
        print('PILOT_EXTERNAL_STARTUP_PREFLIGHT_REJECTED')
        return 1
    print('PILOT_EXTERNAL_STARTUP_PREFLIGHT_MATCH; INTERPRETER_TRUST_AND_DEPLOYMENT_NOT_VERIFIED')
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
