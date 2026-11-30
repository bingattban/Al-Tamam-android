"""Offline provisioning contract for a future single-host Supabase pilot.
No credentials, network, SQL, role grants or activation. An operator must
independently verify project ownership, CA provenance and live permissions.
Direct PostgreSQL only; pooler/IPv4-only sites require separate review.
"""
import hashlib
import hmac
import os
import re
import ssl
import stat
from pathlib import Path
from types import MappingProxyType

from jwks_https import safe_tls_environment

ROLE = 'altamam_fence_gateway'
MAX_CA_BYTES = 65536
SOURCE_ROOT = Path(__file__).resolve().parents[1]


class PilotConfigRejected(Exception):
    """Opaque configuration failure; never expose connection details."""


def require(condition):
    if not condition:
        raise PilotConfigRejected('cloud pilot configuration rejected')


def check_environment():
    # libpq otherwise inherits host, service, credentials and startup settings.
    require(safe_tls_environment() and not any(key.upper().startswith('PG') for key in os.environ))


def check_ca(directory, expected_digest):
    """Validate external CA bytes. Future connection factory must recheck before
    connecting and protect against file replacement. Trust the operator's digest.
    """
    require(type(directory) is str and Path(directory).is_absolute())
    path = Path(directory)
    require(path == path.resolve(strict=True) and not path.is_relative_to(SOURCE_ROOT))
    parent_fd = fd = None
    try:
        parent_fd = os.open(path, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW | os.O_CLOEXEC)
        parent = os.fstat(parent_fd)
        require(parent.st_uid == os.geteuid() and stat.S_IMODE(parent.st_mode) == 0o700)
        fd = os.open('postgres-root.crt', os.O_RDONLY | os.O_NOFOLLOW | os.O_CLOEXEC | os.O_NONBLOCK,
                     dir_fd=parent_fd)
        info = os.fstat(fd)
        require(stat.S_ISREG(info.st_mode) and info.st_nlink == 1 and
                info.st_uid == os.geteuid() and stat.S_IMODE(info.st_mode) == 0o600 and
                0 < info.st_size <= MAX_CA_BYTES)
        data = bytearray()
        while len(data) <= MAX_CA_BYTES:
            piece = os.read(fd, min(8192, MAX_CA_BYTES + 1 - len(data)))
            if not piece:
                break
            data.extend(piece)
        require(len(data) == info.st_size and len(data) <= MAX_CA_BYTES)
        require(hmac.compare_digest(hashlib.sha256(data).hexdigest(), expected_digest))
        pem = data.decode('ascii')
        require('PRIVATE KEY' not in pem and pem.startswith('-----BEGIN CERTIFICATE-----'))
        context = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
        context.load_verify_locations(cadata=pem)
        require(context.cert_store_stats()['x509_ca'] > 0)
        return str(path / 'postgres-root.crt')
    finally:
        if fd is not None:
            os.close(fd)
        if parent_fd is not None:
            os.close(parent_fd)


def prepare_pilot(*, trusted_project_ref, state_directory, ca_sha256):
    """Return immutable non-secret plan data, not a live readiness certificate.
    No connection URI, credential, alternate endpoint, role or enable switch.
    """
    try:
        require(type(trusted_project_ref) is str and re.fullmatch(r'[a-z0-9]{20}', trusted_project_ref))
        require(type(ca_sha256) is str and re.fullmatch(r'[0-9a-f]{64}', ca_sha256))
        check_environment()
        ca_path = check_ca(state_directory, ca_sha256)
        origin = trusted_project_ref + '.supabase.co'
        options = MappingProxyType({
            'host': 'db.' + origin, 'port': 5432, 'dbname': 'postgres',
            'user': ROLE, 'sslmode': 'verify-full', 'sslrootcert': ca_path,
            'ssl_min_protocol_version': 'TLSv1.2', 'gssencmode': 'disable',
            'connect_timeout': 8, 'application_name': 'altamam-fence-pilot',
        })
        return MappingProxyType({
            'issuer': 'https://' + origin + '/auth/v1',
            'revocation_path': str(Path(state_directory) / 'revoked.txt'),
            'database_options': options, 'ca_sha256': ca_sha256,
            'network_enabled': False,
        })
    except Exception:
        raise PilotConfigRejected('cloud pilot configuration rejected') from None


# Candidate identity/privilege screening, NOT a grant manifest or proof that the
# invoker functions can run under this role. No changes to database state.
ROLE_SCREEN_SQL = """
select r.rolname::text,
       session_user = current_user and current_user = r.rolname,
       r.rolcanlogin and not (r.rolsuper or r.rolcreatedb or r.rolcreaterole
                            or r.rolreplication or r.rolbypassrls or r.rolinherit),
       not exists (select 1 from pg_catalog.pg_auth_members m where m.member=r.oid),
       not exists (select 1 from pg_catalog.pg_shdepend d
                   where d.refclassid='pg_catalog.pg_authid'::pg_catalog.regclass
                     and d.refobjid=r.oid and d.deptype='o'),
       not pg_catalog.has_database_privilege(r.oid, current_database(), 'CREATE'),
       not exists (select 1 from pg_catalog.pg_namespace n
                   where pg_catalog.has_schema_privilege(r.oid,n.oid,'CREATE'))
from pg_catalog.pg_roles r where r.rolname = %s
"""

def screen_pilot_role(cursor):
    """Require a direct, non-administrative login on a trusted fresh connection.
    Caller must roll back/close on failure; no credentials, network, or grants.
    Explicit object privileges, PUBLIC grants, RLS, executable function reach,
    and actual fence operations still require an independent full audit.
    """
    try:
        cursor.execute(ROLE_SCREEN_SQL, (ROLE,))
        row = cursor.fetchone()
        require(type(row) is tuple and len(row) == 7 and row[0] == ROLE
                and all(value is True for value in row[1:])
                and cursor.fetchone() is None)
    except Exception:
        raise PilotConfigRejected('cloud pilot configuration rejected') from None
