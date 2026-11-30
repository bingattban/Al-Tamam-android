"""Offline verification of Supabase Auth JWTs against trusted public keys.
Server-only: the issuer and JWKS must come from trusted configuration, never HTTP
input. No retrieval, cache, credentials, deployment or automatic key refresh.
"""
import base64
import json
import re
from types import MappingProxyType
from uuid import UUID

import jwt
from cryptography.hazmat.primitives.asymmetric import ec, rsa

MAX_TOKEN = 32768
REQUIRED = ('iss', 'sub', 'session_id', 'aud', 'role', 'is_anonymous', 'iat', 'exp')


class TokenRejected(Exception):
    """Deliberately opaque authentication failure."""


def require(value):
    if not value:
        raise TokenRejected('token not authorized')


def unique(pairs):
    result = {}
    for key, value in pairs:
        require(key not in result)
        result[key] = value
    return result


def invalid_constant(value):
    raise TokenRejected('token not authorized')


def segment(value):
    require(re.fullmatch(r'[A-Za-z0-9_-]+', value))
    data = base64.urlsafe_b64decode(value + '=' * (-len(value) % 4))
    require(base64.urlsafe_b64encode(data).decode('ascii').rstrip('=') == value)
    return data


def json_segment(value):
    data = json.loads(segment(value).decode('utf-8'), object_pairs_hook=unique,
                      parse_constant=invalid_constant)
    require(type(data) is dict)
    return data


def identifier(value):
    require(type(value) is str and str(UUID(value)) == value and UUID(value).int != 0)


class TrustedJwtVerifier:
    def __init__(self, issuer, jwks):
        try:
            require(type(issuer) is str and re.fullmatch(r'https://[A-Za-z0-9.-]+/auth/v1', issuer))
            require(type(jwks) is dict and type(jwks.get('keys')) is list and 0 < len(jwks['keys']) <= 32)
            keys = {}
            for entry in jwks['keys']:
                require(type(entry) is dict)
                kid, alg = entry.get('kid'), entry.get('alg')
                require(type(kid) is str and re.fullmatch(r'[A-Za-z0-9._-]{1,128}', kid) and kid not in keys)
                require(entry.get('use', 'sig') == 'sig' and entry.get('key_ops', ['verify']) == ['verify'])
                common = {'kty', 'kid', 'alg', 'use', 'key_ops'}
                if alg == 'ES256':
                    require(entry.get('kty') == 'EC' and entry.get('crv') == 'P-256' and entry.keys() <= common | {'crv','x','y'})
                    require(all(len(segment(entry[k])) == 32 for k in ('x','y')))
                    key = jwt.algorithms.ECAlgorithm.from_jwk(json.dumps(entry))
                    require(isinstance(key, ec.EllipticCurvePublicKey) and isinstance(key.curve, ec.SECP256R1))
                elif alg == 'RS256':
                    require(entry.get('kty') == 'RSA' and entry.keys() <= common | {'n','e'})
                    require(256 <= len(segment(entry['n'])) <= 1024 and 1 <= len(segment(entry['e'])) <= 4)
                    key = jwt.algorithms.RSAAlgorithm.from_jwk(json.dumps(entry))
                    require(isinstance(key, rsa.RSAPublicKey) and 2048 <= key.key_size <= 8192)
                else:
                    raise TokenRejected('token not authorized')
                keys[kid] = (alg, key)
            self._issuer = issuer
            self._keys = MappingProxyType(keys)
        except Exception:
            raise TokenRejected('token not authorized') from None

    def __call__(self, token, issuer):
        try:
            require(issuer == self._issuer and type(token) is str and 0 < len(token) <= MAX_TOKEN and token.isascii())
            header_part, payload_part, signature_part = token.split('.')
            header, raw = json_segment(header_part), json_segment(payload_part)
            segment(signature_part)
            require(header.keys() <= {'alg', 'kid', 'typ'} and header.get('typ', 'JWT') == 'JWT')
            alg, key = self._keys[header['kid']]
            require(header.get('alg') == alg)
            # Restrict types before handing values to the library; do not allow coercion.
            for name in ('iat', 'exp') + (('nbf',) if 'nbf' in raw else ()):
                require(type(raw.get(name)) is int and 0 < raw[name] < 10**12)
            require(raw['exp'] > raw['iat'])
            claims = jwt.decode(token, key, algorithms=[alg], issuer=self._issuer,
                                audience='authenticated', leeway=0,
                                options={'require': list(REQUIRED)})
            require(claims == raw and claims['iss'] == self._issuer)
            require(claims['aud'] in ('authenticated', ['authenticated']) and
                    claims['role'] == 'authenticated' and claims['is_anonymous'] is False)
            identifier(claims['sub']); identifier(claims['session_id'])
            # Pass only fields used by require_verified_context. No user metadata/roles.
            return {name: claims[name] for name in REQUIRED + (('nbf',) if 'nbf' in claims else ())}
        except Exception:
            raise TokenRejected('token not authorized') from None


# A deliberately short additional local cache; Supabase's edge cache is separate.
MAX_JWKS_BYTES = 128 * 1024
MAX_KEY_CACHE_SECONDS = 300


class RotatingJwtVerifier:
    """Server-only, fail-closed key snapshots. Refresh is a trusted control-plane
    action, never triggered by an untrusted token. The injected source must
    authenticate HTTPS, enforce deadlines and response bounds. An optional
    hosted-project source is provided by jwks_https; no automatic wiring.
    Revocation tombstones are process-local; restore
    them from trusted configuration on restart before production activation.
    """
    def __init__(self, issuer, *, ttl_seconds=120, clock=None, revoked_kids=()):
        import threading
        import time
        require(type(issuer) is str and re.fullmatch(r'https://[A-Za-z0-9.-]+/auth/v1', issuer))
        require(type(ttl_seconds) is int and 1 <= ttl_seconds <= MAX_KEY_CACHE_SECONDS)
        require(type(revoked_kids) in (tuple, frozenset) and len(revoked_kids) <= 128)
        require(all(type(k) is str and re.fullmatch(r'[A-Za-z0-9._-]{1,128}', k) for k in revoked_kids))
        self._issuer = issuer
        self._endpoint = issuer + '/.well-known/jwks.json'
        self._ttl = ttl_seconds
        self._clock = clock if clock is not None else time.monotonic
        self._lock = threading.Lock()
        self._last = None
        self._snapshot = None
        self._deadline = None
        self._generation = 0
        self._refreshing = False
        self._revoked = set(revoked_kids)
        self._disabled = False

    def _clear(self):
        self._snapshot = self._deadline = None
        self._generation += 1

    def _now(self):
        import math
        try:
            now = self._clock()
            require(type(now) in (int, float) and math.isfinite(now) and now >= 0)
            require(self._last is None or now >= self._last)
            self._last = now
            return now
        except Exception:
            self._clear()
            raise TokenRejected('token not authorized') from None

    def invalidate(self):
        """Invalidate immediately, including any in-flight refresh result."""
        with self._lock:
            self._clear()

    def revoke(self, kid):
        """Emergency local denial. A stale source cannot restore this key."""
        require(type(kid) is str and re.fullmatch(r'[A-Za-z0-9._-]{1,128}', kid))
        with self._lock:
            self._clear()
            if len(self._revoked) >= 128 and kid not in self._revoked:
                self._disabled = True
                raise TokenRejected('token not authorized')
            self._revoked.add(kid)

    def refresh(self, trusted_source):
        """Atomically replace the entire set from the configured discovery URL.
        Failed or invalid refreshes leave no usable snapshot, including old keys.
        Concurrent refreshes cannot publish over each other or over invalidation.
        """
        with self._lock:
            require(not self._refreshing and not self._disabled)
            self._clear()
            started = self._now()
            generation = self._generation
            self._refreshing = True
        try:
            body = trusted_source(self._endpoint)
            require(type(body) is bytes and 0 < len(body) <= MAX_JWKS_BYTES)
            jwks = json.loads(body.decode('utf-8'), object_pairs_hook=unique,
                              parse_constant=invalid_constant)
            require(type(jwks) is dict and jwks.keys() == {'keys'})
            verifier = TrustedJwtVerifier(self._issuer, jwks)
            with self._lock:
                require(generation == self._generation and not self._disabled)
                # Reject the whole stale set rather than silently accepting it.
                require(not self._revoked.intersection(verifier._keys))
                now = self._now()
                deadline = started + self._ttl
                require(now < deadline)
                self._snapshot, self._deadline = verifier, deadline
        except Exception:
            raise TokenRejected('token not authorized') from None
        finally:
            with self._lock:
                self._refreshing = False

    def __call__(self, token, issuer):
        with self._lock:
            now = self._now()
            if self._deadline is not None and now >= self._deadline:
                self._clear()
            require(self._snapshot is not None and not self._disabled)
            claims = self._snapshot(token, issuer)
            if self._now() >= self._deadline:
                self._clear()
                raise TokenRejected('token not authorized')
            return claims
