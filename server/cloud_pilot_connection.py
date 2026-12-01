"""Explicit server-side connection factory candidate; never wired automatically.

Trusted host supplies the connector (future psycopg.connect), password provider,
and independently approved project/CA. No CLI, environment credentials or
network at construction. No pooler, role override, retries or schema writes.
A dedicated OS identity, private state directory, exact privilege audit and
hard outer worker deadline remain required before deployment.
"""
import hashlib
import hmac
import os
from pathlib import Path
import stat
import tempfile

from cloud_pilot_plan import (MAX_CA_BYTES, PilotConfigRejected, check_environment,
                              prepare_pilot, require, screen_pilot_role)

TLS_SQL = ("select ssl, version from pg_catalog.pg_stat_ssl "
           "where pid = pg_catalog.pg_backend_pid()")


def snapshot_ca(path, digest, directory):
    # Reopen without following links and pin the exact bytes handed to libpq.
    fd = os.open(path, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK | os.O_CLOEXEC)
    try:
        info = os.fstat(fd)
        require(stat.S_ISREG(info.st_mode) and info.st_uid == os.geteuid()
                and info.st_nlink == 1 and stat.S_IMODE(info.st_mode) == 0o600)
        with os.fdopen(fd, 'rb', closefd=False) as stream:
            data = stream.read(MAX_CA_BYTES + 1)
        require(0 < len(data) <= MAX_CA_BYTES and len(data) == info.st_size)
        require(hmac.compare_digest(hashlib.sha256(data).hexdigest(), digest))
    finally:
        os.close(fd)
    target = Path(directory) / 'verified-root.crt'
    out = os.open(target, os.O_WRONLY | os.O_CREAT | os.O_EXCL | os.O_NOFOLLOW, 0o600)
    with os.fdopen(out, 'wb') as stream:
        stream.write(data)
    return str(target)


class PilotConnectionFactory:
    def __init__(self, *, trusted_project_ref, state_directory, ca_sha256,
                 password_provider, connector):
        require(callable(password_provider) and callable(connector))
        self._settings = dict(trusted_project_ref=trusted_project_ref,
                              state_directory=state_directory, ca_sha256=ca_sha256)
        # Reuse existing offline preflight; does not fetch credentials or connect.
        prepare_pilot(**self._settings)
        self._password = password_provider
        self._connector = connector

    def __call__(self):
        connection = None
        try:
            plan = prepare_pilot(**self._settings)
            options = dict(plan['database_options'])
            password = self._password()
            require(type(password) is str and 0 < len(password) <= 4096 and '\x00' not in password)
            check_environment()
            # Snapshot inside a private per-call directory. The host must exclude
            # other writers with the same OS identity and protect parent paths.
            with tempfile.TemporaryDirectory(prefix='fence-ca-', dir=self._settings['state_directory']) as tmp:
                options['sslrootcert'] = snapshot_ca(options['sslrootcert'], plan['ca_sha256'], tmp)
                # Do not inherit client certificates or a password file from HOME.
                options.update(sslcert=str(Path(tmp) / 'no-client.crt'),
                               sslkey=str(Path(tmp) / 'no-client.key'),
                               passfile=str(Path(tmp) / 'no-passfile'),
                               options='-c statement_timeout=15000 -c lock_timeout=5000',
                               autocommit=False)
                check_environment()
                connection = self._connector(password=password, **options)
            del password
            require(connection.autocommit is False and connection.closed is False)
            with connection.cursor() as cursor:
                cursor.execute(TLS_SQL)
                row = cursor.fetchone()
                require(type(row) is tuple and len(row) == 2 and row[0] is True
                        and row[1] in ('TLSv1.2', 'TLSv1.3') and cursor.fetchone() is None)
                screen_pilot_role(cursor)
            # Clear the screening transaction before the gateway begins its own.
            connection.rollback()
            return connection
        except Exception:
            if connection is not None:
                try:
                    connection.rollback()
                except Exception:
                    pass
                try:
                    connection.close()
                except Exception:
                    pass
            raise PilotConfigRejected('cloud pilot connection rejected') from None
