"""Explicit unauthenticated external HTTPS check for a reviewed staging pilot.

No token, credentials, database operation, redirects, retries or activation.
An external process timeout is required for hard wall-clock bounds.
"""
import argparse
import http.client
from pathlib import Path
import re
import ssl
import sys
import time

sys.path.insert(0, str(Path(__file__).resolve().parent))

from cloud_pilot_plan import require
from fence_http_boundary import PATH, reject
from jwks_https import safe_tls_environment

BODY = b'{}'


def check_authority(authority):
    require(type(authority) is str and len(authority) <= 253)
    require(re.fullmatch(
        r'[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?'
        r'(?:\.[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?)+', authority))
    require(re.search(r'\.[a-z][a-z0-9-]*$', authority))


def verify_response(response, remaining):
    expected = reject(401)
    require(response.version == 11 and response.status == expected.status)
    for name, value in (*expected.headers, ('Connection', 'close')):
        require(response.headers.get_all(name, []) == [value])
    for name in ('Transfer-Encoding', 'Content-Encoding', 'Location', 'Set-Cookie'):
        require(not response.headers.get_all(name, []))
    require(response.read(len(expected.body) + 1) == expected.body)
    remaining()


def verify(authority, *, connection_factory=http.client.HTTPSConnection):
    check_authority(authority)
    require(safe_tls_environment())
    deadline = time.monotonic() + 10

    def remaining():
        seconds = deadline - time.monotonic()
        require(seconds > 0)
        return seconds

    context = ssl.create_default_context(purpose=ssl.Purpose.SERVER_AUTH)
    context.minimum_version = ssl.TLSVersion.TLSv1_2
    context.set_alpn_protocols(['http/1.1'])
    require(context.check_hostname and context.verify_mode == ssl.CERT_REQUIRED
            and context.keylog_filename is None and safe_tls_environment())
    connection = response = None
    try:
        connection = connection_factory(authority, port=443, context=context,
                                        timeout=remaining())
        connection.connect()
        sock = connection.sock
        require(sock.version() in ('TLSv1.2', 'TLSv1.3'))
        require(sock.selected_alpn_protocol() in (None, 'http/1.1'))
        sock.settimeout(remaining())
        # No Authorization header and an intentionally invalid empty object.
        # A compliant fence service rejects this before any business operation.
        connection.request('POST', PATH, body=BODY, headers={
            'Content-Type': 'application/json', 'Content-Length': str(len(BODY)),
            'Accept-Encoding': 'identity', 'Cache-Control': 'no-cache',
            'Connection': 'close',
        })
        sock.settimeout(remaining())
        response = connection.getresponse()
        sock.settimeout(remaining())
        verify_response(response, remaining)
    finally:
        try:
            if response is not None:
                response.close()
        finally:
            if connection is not None:
                connection.close()


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--staging-authority', required=True)
    parser.add_argument('--confirm-unauthenticated-probe', action='store_true', required=True)
    args = parser.parse_args(argv)
    try:
        verify(args.staging_authority)
    except Exception:
        print('PILOT_HTTPS_PROBE_REJECTED')
        return 1
    print('PILOT_HTTPS_NEGATIVE_PROBE_MATCH; AUTH_DATABASE_AND_ANDROID_NOT_VERIFIED')
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
