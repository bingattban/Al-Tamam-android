"""Offline TLS certificate identity and lifetime checks, not chain trust proof."""
from datetime import datetime, timezone
import ipaddress
import re

from cryptography import x509
from cryptography.x509.oid import ExtendedKeyUsageOID

_PEM = re.compile(rb'-----BEGIN CERTIFICATE-----\s+[A-Za-z0-9+/=\s]+?-----END CERTIFICATE-----')


def verify_certificate_identity(pem, authority, *, now=None):
    """Require exact DNS SAN (no CN fallback or wildcard), valid chain dates,
    and a non-CA leaf suitable for TLS server use. No trust-path assertion.
    Caller checks the private key match and pinned bytes separately.
    """
    if type(pem) is not bytes or not 0 < len(pem) <= 131072:
        raise ValueError('invalid certificate chain')
    if type(authority) is not str or not authority or not authority.isascii():
        raise ValueError('invalid DNS authority')
    try:
        ipaddress.ip_address(authority)
    except ValueError:
        pass
    else:
        raise ValueError('DNS authority required')
    now = datetime.now(timezone.utc) if now is None else now
    if not isinstance(now, datetime) or now.utcoffset() is None:
        raise ValueError('aware certificate clock required')
    certificates = []
    end = 0
    for match in _PEM.finditer(pem):
        if pem[end:match.start()].strip() or len(certificates) >= 8:
            raise ValueError('invalid certificate chain')
        cert = x509.load_pem_x509_certificate(match.group())
        # cryptography 41 on Ubuntu uses naive UTC properties; newer versions
        # expose timezone-aware properties. Do not evaluate the old API eagerly.
        if hasattr(cert, 'not_valid_before_utc'):
            start, stop = cert.not_valid_before_utc, cert.not_valid_after_utc
        else:
            start = cert.not_valid_before.replace(tzinfo=timezone.utc)
            stop = cert.not_valid_after.replace(tzinfo=timezone.utc)
        if not start <= now < stop:
            raise ValueError('certificate outside validity period')
        certificates.append(cert)
        end = match.end()
    if not certificates or pem[end:].strip():
        raise ValueError('invalid certificate chain')
    leaf = certificates[0]
    san = leaf.extensions.get_extension_for_class(x509.SubjectAlternativeName).value
    if authority.lower() not in {name.lower() for name in san.get_values_for_type(x509.DNSName)}:
        raise ValueError('certificate DNS identity mismatch')
    try:
        constraints = leaf.extensions.get_extension_for_class(x509.BasicConstraints).value
    except x509.ExtensionNotFound:
        pass
    else:
        if constraints.ca:
            raise ValueError('CA certificate cannot be the server leaf')
    try:
        usage = leaf.extensions.get_extension_for_class(x509.ExtendedKeyUsage).value
    except x509.ExtensionNotFound:
        pass
    else:
        if ExtendedKeyUsageOID.SERVER_AUTH not in usage:
            raise ValueError('certificate lacks TLS server usage')
