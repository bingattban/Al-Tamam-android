"""Synthetic P-256 public JWK fixture encoder, independent of PyJWT versions.

RFC 7518 section 6.2.1: x and y are full-width 32-octet coordinates.
PyJWT 2.7.0 to_jwk encodes integers with minimal length; random keys
with leading zero octets can therefore fail strict verification.
This helper is for test keys only, never received or production JWKs.
"""
import base64


def p256_jwk(public_key, kid):
    if public_key.curve.name != 'secp256r1':
        raise ValueError('expected P-256 fixture')
    numbers = public_key.public_numbers()
    def coordinate(n):
        return base64.urlsafe_b64encode(n.to_bytes(32, 'big')).decode('ascii').rstrip('=')
    return dict(kty='EC', crv='P-256', kid=kid, alg='ES256',
                x=coordinate(numbers.x), y=coordinate(numbers.y))
