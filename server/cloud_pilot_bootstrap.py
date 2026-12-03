"""Trusted offline provisioning and explicit child bootstrap.

No public bind, automatic deployment, schema changes, or implicit project.
A reviewed operator must provision a private directory and independently audit
live database privileges before invoking the child from an external supervisor.
This module has no live-launch CLI; the CLI only validates local files.
"""
import argparse
import hashlib
import hmac
import json
import os
from pathlib import Path
import re
import socket
import ssl
import stat
import tempfile

from cloud_pilot_plan import PilotConfigRejected, prepare_pilot, require, SOURCE_ROOT
from cloud_pilot_runtime import PilotRuntime
from cloud_pilot_listener import PilotListener
from cloud_pilot_child import run_signal_child
from jwt_verifier import unique
from pilot_certificate import verify_certificate_identity
from pilot_tls_trust import verify_server_trust
from cloud_pilot_connection import PilotConnectionFactory
from pilot_startup_review import MAX_APPROVAL_BYTES, parse_approval, review_connection

CONFIG_KEYS = frozenset(('project_ref', 'ca_sha256', 'authority', 'port',
                         'certificate_sha256', 'key_sha256', 'https_ca_sha256', 'review_sha256'))


def private_bytes(directory, name, limit):
    """Read only a bounded owner-private regular file without following links."""
    parent = fd = None
    try:
        require(type(directory) is str and Path(directory).is_absolute())
        path = Path(directory)
        require(path == path.resolve(strict=True) and not path.is_relative_to(SOURCE_ROOT))
        parent = os.open(path, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW | os.O_CLOEXEC)
        st = os.fstat(parent)
        require(st.st_uid == os.geteuid() and stat.S_IMODE(st.st_mode) == 0o700)
        fd = os.open(name, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK | os.O_CLOEXEC,
                     dir_fd=parent)
        st = os.fstat(fd)
        require(stat.S_ISREG(st.st_mode) and st.st_uid == os.geteuid() and
                stat.S_IMODE(st.st_mode) == 0o600 and st.st_nlink == 1 and
                0 < st.st_size <= limit)
        with os.fdopen(fd, 'rb', closefd=False) as stream:
            data = stream.read(limit + 1)
        require(len(data) == st.st_size and len(data) <= limit)
        return data
    except Exception:
        raise PilotConfigRejected('pilot private file rejected') from None
    finally:
        if fd is not None:
            os.close(fd)
        if parent is not None:
            os.close(parent)


def password_provider(directory):
    """Return a deferred reader; never put credentials in argv or environment."""
    def read():
        try:
            value = private_bytes(directory, 'database-password', 4096).decode('utf-8')
            require(value and not any(c in value for c in ('\x00', '\n', '\r')))
            return value
        except Exception:
            raise PilotConfigRejected('pilot credential rejected') from None
    return read


def read_approval(directory, config):
    data=private_bytes(directory,'database-review.json',MAX_APPROVAL_BYTES)
    require(hmac.compare_digest(hashlib.sha256(data).hexdigest(),config['review_sha256']))
    return parse_approval(data,project_ref=config['project_ref'])


def load_local(directory):
    """Validate config, CA, and TLS keypair locally, without network or SQL."""
    try:
        config = json.loads(private_bytes(directory, 'pilot.json', 4096),
                            object_pairs_hook=unique)
        require(type(config) is dict and config.keys() == CONFIG_KEYS)
        for field in ('ca_sha256', 'certificate_sha256', 'key_sha256', 'https_ca_sha256', 'review_sha256'):
            require(type(config[field]) is str and re.fullmatch(r'[0-9a-f]{64}', config[field]))
        authority = config['authority']
        require(type(authority) is str and len(authority) <= 253 and
                re.fullmatch(r'[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?(?:\.[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?)+', authority))
        require(type(config['port']) is int and 1024 <= config['port'] <= 65535)
        plan = prepare_pilot(trusted_project_ref=config['project_ref'],
                             state_directory=directory, ca_sha256=config['ca_sha256'])
        cert = private_bytes(directory, 'https-chain.pem', 131072)
        key = private_bytes(directory, 'https-key.pem', 32768)
        require(hmac.compare_digest(hashlib.sha256(cert).hexdigest(), config['certificate_sha256']))
        require(hmac.compare_digest(hashlib.sha256(key).hexdigest(), config['key_sha256']))
        roots = private_bytes(directory, 'https-root.pem', 131072)
        require(hmac.compare_digest(hashlib.sha256(roots).hexdigest(), config['https_ca_sha256']))
        verify_certificate_identity(cert, authority)
        context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        context.minimum_version = ssl.TLSVersion.TLSv1_2
        context.set_alpn_protocols(['http/1.1'])
        # Snapshot exact checked bytes to prevent path replacement before loading.
        with tempfile.TemporaryDirectory(prefix='pilot-tls-', dir=directory) as tmp:
            cert_path = Path(tmp)/'cert.pem'
            key_path = Path(tmp)/'key.pem'
            for path, data in ((cert_path, cert), (key_path, key)):
                fd = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL | os.O_NOFOLLOW, 0o600)
                with os.fdopen(fd, 'wb') as stream:
                    stream.write(data)
            # Empty password prevents interactive prompting for encrypted keys.
            context.load_cert_chain(cert_path, key_path, password='')
        verify_server_trust(context, authority, roots)
        read_approval(directory,config)
        return config, plan, context
    except Exception:
        raise PilotConfigRejected('pilot local configuration rejected') from None


def run_reviewed_child(directory, *, expected_project_ref, watchdog_fd, connector):
    """Explicit child composition for a separately reviewed supervisor launch.

    Operator must first review the live role, HTTPS trust-anchor provenance,
    certificate revocation and Android trust, containment and network route. This function never provisions the database.
    Bind only IPv4 loopback; external exposure is a separate operator decision.
    """
    runtime = sock = listener = None
    try:
        config, plan, context = load_local(directory)
        require(type(expected_project_ref) is str and config['project_ref']==expected_project_ref)
        approval=read_approval(directory,config)
        factory=PilotConnectionFactory(trusted_project_ref=config['project_ref'],
                                       state_directory=directory,ca_sha256=plan['ca_sha256'],
                                       password_provider=password_provider(directory),
                                       connector=connector)
        review_connection(factory,approval=approval,project_ref=config['project_ref'])
        runtime = PilotRuntime(trusted_project_ref=config['project_ref'],
                               state_directory=directory, ca_sha256=plan['ca_sha256'],
                               password_provider=password_provider(directory),
                               connector=connector)
        sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        sock.bind(('127.0.0.1', config['port']))
        sock.listen(8)
        listener = PilotListener(sock, runtime, context=context,
                                 authority=config['authority'], workers=4)
    except Exception:
        if sock is not None:
            sock.close()
        if runtime is not None:
            runtime.shutdown(timeout_ms=0)
        return 1
    # Child loop owns shutdown and watchdog descriptor after validation.
    try:
        return run_signal_child(runtime, listener, watchdog_fd=watchdog_fd)
    except Exception:
        listener.shutdown(timeout_ms=0)
        return 1


def main():
    parser = argparse.ArgumentParser(description='Offline pilot configuration check only')
    parser.add_argument('--check', required=True, metavar='PRIVATE_DIRECTORY')
    args = parser.parse_args()
    try:
        load_local(args.check)
    except Exception:
        print('PILOT_LOCAL_CONFIG_REJECTED')
        return 1
    print('PILOT_LOCAL_CONFIG_VALID; LIVE_ROLE_AND_DEPLOYMENT_NOT_VERIFIED')
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
