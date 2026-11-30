"""Explicit server-side discovery source; no automatic refresh or Android wiring.
Only a configured canonical hosted Supabase issuer is supported. TLS uses the
system trust store; no credentials, environment proxies, redirects or retries.
Socket inactivity is bounded; the elapsed deadline also rejects late results.
DNS resolution and a trickling HTTP header are not hard wall-clock bounded by
stdlib http.client; production deployment must enforce an outer worker deadline.
"""
import http.client
import os
import re
import ssl
import time

from jwt_verifier import MAX_JWKS_BYTES, TokenRejected, require

PATH = '/auth/v1/.well-known/jwks.json'
ISSUER_PATTERN = r'https://([a-z0-9]{20}\.supabase\.co)/auth/v1'
TLS_ENVIRONMENT = frozenset({'SSL_CERT_FILE', 'SSL_CERT_DIR', 'SSLKEYLOGFILE',
                             'OPENSSL_CONF', 'OPENSSL_MODULES', 'OPENSSL_CONF_INCLUDE'})


def safe_tls_environment():
    # Reject rather than mutating the process environment, including empty values.
    return not any(key.upper() in TLS_ENVIRONMENT for key in os.environ)


class HttpsJwksSource:
    def __init__(self, issuer, *, timeout_seconds=8):
        require(type(issuer) is str)
        match = re.fullmatch(ISSUER_PATTERN, issuer)
        require(match is not None)
        require(type(timeout_seconds) is int and 1 <= timeout_seconds <= 15)
        self._host = match.group(1)
        self._url = 'https://' + self._host + PATH
        self._timeout = timeout_seconds

    def __call__(self, url):
        connection = response = None
        try:
            require(type(url) is str and url == self._url)
            deadline = time.monotonic() + self._timeout

            def remaining():
                seconds = deadline - time.monotonic()
                require(seconds > 0)
                return seconds

            require(safe_tls_environment())
            context = ssl.create_default_context(purpose=ssl.Purpose.SERVER_AUTH)
            context.minimum_version = ssl.TLSVersion.TLSv1_2
            require(context.check_hostname and context.verify_mode == ssl.CERT_REQUIRED and
                    context.keylog_filename is None and safe_tls_environment())
            connection = http.client.HTTPSConnection(self._host, port=443,
                                                     context=context, timeout=remaining())
            connection.connect()
            sock = connection.sock
            sock.settimeout(remaining())
            connection.request('GET', PATH, headers={
                'Accept': 'application/json', 'Accept-Encoding': 'identity',
                'Cache-Control': 'no-cache', 'Connection': 'close',
            })
            sock.settimeout(remaining())
            response = connection.getresponse()
            remaining()
            require(response.status == 200)
            headers = response.headers

            def single(name):
                values = headers.get_all(name, [])
                require(len(values) <= 1)
                return values[0] if values else None

            content_type = single('Content-Type')
            require(content_type is not None and re.fullmatch(
                r'application/(?:json|jwk-set\+json)(?:\s*;\s*charset\s*=\s*(?:utf-8|"utf-8"))?\s*',
                content_type, re.IGNORECASE))
            encoding = single('Content-Encoding')
            require(encoding is None or encoding.lower().strip() == 'identity')
            transfer = single('Transfer-Encoding')
            length = single('Content-Length')
            # Strict framing: exactly one supported framing scheme; do not accept
            # an ambiguous or unbounded close-delimited body.
            require((transfer is None) != (length is None))
            expected = None
            if length is not None:
                require(re.fullmatch(r'[0-9]{1,6}', length))
                expected = int(length)
                require(0 < expected <= MAX_JWKS_BYTES)
            else:
                require(transfer.lower().strip() == 'chunked' and response.chunked)
            body = bytearray()
            while True:
                sock.settimeout(remaining())
                piece = response.read1(min(8192, MAX_JWKS_BYTES + 1 - len(body)))
                remaining()
                if not piece:
                    break
                body.extend(piece)
                require(len(body) <= MAX_JWKS_BYTES)
                if expected is not None and len(body) == expected:
                    break
            require(body and (expected is None or len(body) == expected))
            remaining()
            return bytes(body)
        except Exception:
            raise TokenRejected('token not authorized') from None
        finally:
            if response is not None:
                try:
                    response.close()
                except Exception:
                    pass
            if connection is not None:
                try:
                    connection.close()
                except Exception:
                    pass
