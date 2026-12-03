"""Offline native runtime review in an independently trusted installed pilot venv.

Run only after independent wheel, vulnerability, host and installation review.
Imports installed psycopg and cryptography only after approved metadata matches.
No network, database connection, installation, service start or deployment.
"""
import argparse
import hashlib
import hmac
import json
import re
import ssl

import pilot_host_dependency_review as dependency
import pilot_host_wheel_target_review as target
from pilot_host_wheelhouse_review import unique

FORMAT = 'altamam-pilot-native-runtime-review-v1'
HEX = re.compile(r'[0-9a-f]{64}')


def load_approval(data, digest, target_digest):
    if (type(data) is not bytes or not 0 < len(data) <= dependency.MAX_APPROVAL or
            not isinstance(digest, str) or not HEX.fullmatch(digest) or
            not hmac.compare_digest(hashlib.sha256(data).hexdigest(), digest)):
        raise ValueError('native approval digest rejected')
    approved = json.loads(data, object_pairs_hook=unique)
    if (type(approved) is not dict or
            set(approved) != {'format', 'target_sha256', 'installed', 'native'} or
            approved['format'] != FORMAT or approved['target_sha256'] != target_digest or
            dependency.canonical(approved) != data):
        raise ValueError('invalid native approval or target binding')
    validate_native(approved['native'])
    return approved


def validate_native(native):
    if (type(native) is not dict or set(native) != {
            'psycopg_impl', 'libpq_runtime', 'libpq_build',
            'stdlib_openssl_number', 'cryptography_openssl_text',
            'cryptography_openssl_number'}):
        raise ValueError('invalid native inventory')
    if native['psycopg_impl'] not in ('python', 'c', 'binary'):
        raise ValueError('invalid psycopg implementation')
    for name in ('libpq_runtime', 'libpq_build', 'stdlib_openssl_number',
                 'cryptography_openssl_number'):
        if type(native[name]) is not int or not 0 < native[name] < 2**64:
            raise ValueError('invalid native version number')
    version = native['cryptography_openssl_text']
    if (not isinstance(version, str) or not 0 < len(version) <= 256 or
            not version.startswith('OpenSSL ') or any(ord(c) < 32 or ord(c) == 127 for c in version)):
        raise ValueError('invalid cryptography OpenSSL version')


def native_probe():
    from psycopg import pq
    from cryptography.hazmat.backends.openssl.backend import backend

    observed = dict(psycopg_impl=pq.__impl__, libpq_runtime=pq.version(),
                    libpq_build=pq.__build_version__,
                    stdlib_openssl_number=ssl.OPENSSL_VERSION_NUMBER,
                    cryptography_openssl_text=backend.openssl_version_text(),
                    cryptography_openssl_number=backend.openssl_version_number())
    validate_native(observed)
    return observed


def verify(*, approval, expected_sha256, target_approval, target_sha256):
    expected = target.parse_target(target_approval, target_sha256)
    approved = load_approval(approval, expected_sha256, target_sha256)
    observed = dependency.current_snapshot()
    if dependency.canonical(observed) != dependency.canonical(approved['installed']):
        raise ValueError('installed metadata mismatch')
    if any(observed['distributions'].get(name) != version
           for name, version in expected['distributions'].items()):
        raise ValueError('installed target distribution mismatch')
    # Import only in the independently reviewed venv, after checking metadata.
    # Metadata is not proof of integrity; the independent installation review
    # and trust in interpreter/startup files remain prerequisites.
    native = native_probe()
    if dependency.canonical(native) != dependency.canonical(approved['native']):
        raise ValueError('native runtime mismatch')
    return len(expected['distributions'])


def main(argv=None):
    parser = argparse.ArgumentParser(description='Offline native runtime review; no database connection')
    for name in ('approval', 'expected-sha256', 'target-approval', 'target-sha256'):
        parser.add_argument('--'+name, required=True)
    args = parser.parse_args(argv)
    try:
        verify(approval=dependency.read_approval(args.approval),
               expected_sha256=args.expected_sha256,
               target_approval=dependency.read_approval(args.target_approval),
               target_sha256=args.target_sha256)
    except Exception:
        print('PILOT_NATIVE_RUNTIME_REJECTED')
        return 1
    print('PILOT_NATIVE_RUNTIME_MATCH; NATIVE_INTEGRITY_VULNERABILITIES_AND_DEPLOYMENT_NOT_VERIFIED')
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
