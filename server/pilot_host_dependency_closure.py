"""Offline validation of approved wheel dependency closure using trusted packaging.

The reviewer supplies packaging from a separately trusted environment, not
from the wheelhouse under review. No installation, imports from the reviewed
wheels, network access or dependency resolution are performed.
"""
import argparse
import hashlib
import hmac
import json
import re

from pilot_host_dependency_review import canonical, read_approval, REQUIRED, normalized_name
from pilot_host_wheelhouse_review import unique
from pilot_host_wheel_metadata_review import collect

FORMAT = 'altamam-pilot-dependency-closure-v1'
ENV_KEYS = frozenset(('implementation_name', 'implementation_version', 'os_name',
                      'platform_machine', 'platform_release', 'platform_system',
                      'platform_version', 'python_full_version',
                      'platform_python_implementation', 'python_version', 'sys_platform'))
MAX_REVIEW = 64 * 1024
MAX_DECLARATIONS = 256
MAX_EXTRAS = 32


def load_review(data, expected_sha256):
    if (not isinstance(data, bytes) or not 0 < len(data) <= MAX_REVIEW or
        not re.fullmatch(r'[0-9a-f]{64}', expected_sha256) or
        not hmac.compare_digest(hashlib.sha256(data).hexdigest(), expected_sha256)):
        raise ValueError('dependency closure approval digest rejected')
    approved = json.loads(data, object_pairs_hook=unique)
    if (not isinstance(approved, dict) or set(approved) != {'format', 'environment', 'roots'} or
        approved['format'] != FORMAT or canonical(approved) != data):
        raise ValueError('invalid closure approval')
    env = approved['environment']
    roots = approved['roots']
    if (not isinstance(env, dict) or set(env) != ENV_KEYS or
        any(not isinstance(v, str) or len(v) > 256 or any(ord(c) < 32 for c in v)
            for v in env.values())):
        raise ValueError('invalid marker environment')
    if (env['implementation_name'] != 'cpython' or env['platform_python_implementation'] != 'CPython' or
        env['sys_platform'] != 'linux' or env['os_name'] != 'posix' or env['platform_system'] != 'Linux'):
        raise ValueError('unsupported pilot environment')
    if not isinstance(roots, dict) or set(roots) != REQUIRED:
        raise ValueError('required runtime roots mismatch')
    for extras in roots.values():
        if (not isinstance(extras, list) or len(extras) > MAX_EXTRAS or
            any(not isinstance(e, str) or normalized_name(e) != e for e in extras) or
            len(set(extras)) != len(extras) or extras != sorted(extras)):
            raise ValueError('invalid approved root extras')
    return approved


def verify_closure(evidence, approved):
    from packaging.requirements import Requirement
    from packaging.specifiers import SpecifierSet
    from packaging.version import Version

    env = approved['environment']
    python = Version(env['python_full_version'])
    if (env['python_version'] != f'{python.major}.{python.minor}' or
        Version(env['implementation_version']) != python):
        raise ValueError('inconsistent approved Python version')
    packages = {}
    for item in evidence:
        name = item['name']
        if name in packages:
            raise ValueError('duplicate wheel distribution')
        version = Version(item['version'])
        if item['requires_python'] and not SpecifierSet(item['requires_python']).contains(python, prereleases=True):
            raise ValueError('Requires-Python mismatch')
        provided = [normalized_name(e) for e in item['provides_extra']]
        if len(provided) > MAX_EXTRAS or len(set(provided)) != len(provided):
            raise ValueError('duplicate or excessive declared extras')
        if len(item['requires_dist']) > MAX_DECLARATIONS:
            raise ValueError('excessive dependency declarations')
        requirements = [Requirement(raw) for raw in item['requires_dist']]
        if any(req.url is not None for req in requirements):
            raise ValueError('direct URL dependency rejected')
        packages[name] = (version, set(provided), requirements)
    requested = {name: set(extras) for name, extras in approved['roots'].items()}
    processed = {}
    # Extras propagate until no new distribution/extra request remains.
    while True:
        pending = [name for name, extras in requested.items()
                   if name not in processed or extras != processed[name]]
        if not pending:
            break
        for name in sorted(pending):
            if name not in packages:
                raise ValueError('required distribution missing')
            version, provides, requirements = packages[name]
            extras = set(requested[name])
            if not extras <= provides:
                raise ValueError('requested extra not provided')
            processed[name] = extras
            for req in requirements:
                if req.marker is not None and not any(
                    req.marker.evaluate(environment=dict(env, extra=extra))
                    for extra in sorted(extras | {''})
                ):
                    continue
                dep = normalized_name(req.name)
                if dep not in packages:
                    raise ValueError('required distribution missing')
                if not req.specifier.contains(packages[dep][0], prereleases=None):
                    raise ValueError('dependency version mismatch')
                requested.setdefault(dep, set()).update(normalized_name(e) for e in req.extras)
    if set(packages) != set(requested):
        raise ValueError('unreachable wheel distribution')
    return len(packages)


def verify(path, *, approval, expected_sha256, closure_approval, closure_sha256):
    approved = load_review(closure_approval, closure_sha256)
    evidence = collect(path, approval=approval, expected_sha256=expected_sha256)
    return verify_closure(evidence, approved)


def main(argv=None):
    parser = argparse.ArgumentParser(description='Offline pilot dependency closure review')
    parser.add_argument('--wheelhouse', required=True)
    parser.add_argument('--approval', required=True)
    parser.add_argument('--expected-sha256', required=True)
    parser.add_argument('--closure-approval', required=True)
    parser.add_argument('--closure-sha256', required=True)
    args = parser.parse_args(argv)
    try:
        verify(args.wheelhouse, approval=read_approval(args.approval),
               expected_sha256=args.expected_sha256,
               closure_approval=read_approval(args.closure_approval),
               closure_sha256=args.closure_sha256)
    except Exception:
        print('PILOT_DEPENDENCY_CLOSURE_REJECTED')
        return 1
    print('PILOT_DEPENDENCY_CLOSURE_MATCH; VULNERABILITY_AND_INSTALLATION_NOT_VERIFIED')
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
