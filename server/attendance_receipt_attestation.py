"""Isolated signed receipt evidence candidate, not a deployed endpoint.

The independently reviewed deployment digest and private signing key must be
supplied by trusted composition. The client pins the matching public key from
an independent approval channel. No key generation, storage or HTTP activation.
"""
import re

from cryptography.hazmat.primitives import hashes
from cryptography.hazmat.primitives.asymmetric import padding, rsa
from attendance_receipt_gateway import lookup, ReceiptUnconfirmed
from fence_gateway import MAX_BYTES, require

DOMAIN = b'altamam-receipt-attestation-v1\n'


class ReceiptAttestor:
    def __init__(self, deployment_sha256, private_key):
        require(type(deployment_sha256) is str and
                re.fullmatch(r'[0-9a-f]{64}', deployment_sha256))
        require(isinstance(private_key, rsa.RSAPrivateKey) and
                private_key.key_size == 3072 and
                private_key.public_key().public_numbers().e == 65537)
        self._prefix = DOMAIN + deployment_sha256.encode('ascii') + b'\n'
        self._key = private_key

    def read(self, body, token, *, issuer, verify_jwt, connect):
        """Sign only the exact authenticated response after restricted lookup commits."""
        try:
            raw = lookup(body, token, issuer=issuer, verify_jwt=verify_jwt,
                         connect=connect, restricted_execution=True)
            require(type(raw) is bytes and 0 < len(raw) <= MAX_BYTES and raw.isascii())
            signature = self._key.sign(self._prefix + raw, padding.PKCS1v15(), hashes.SHA256())
            require(type(signature) is bytes and len(signature) == 384)
            return raw, signature
        except Exception:
            raise ReceiptUnconfirmed('attendance receipt outcome unconfirmed') from None
