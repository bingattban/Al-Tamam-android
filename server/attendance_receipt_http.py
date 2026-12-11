"""Isolated receipt-only HTTP/TLS composition for disposable acceptance.

No production listener or automatic activation. Restricted execution only.
"""
import base64
import json
import time

from attendance_receipt_attestation import ReceiptAttestor
from attendance_receipt_gateway import ReceiptUnconfirmed, parse_request, lookup
from fence_gateway import MAX_BYTES, require, unique
from fence_http_boundary import Response, validate_request, reply, reject
from fence_host import FenceHost
from fence_service import FenceService

PATH = '/v1/attendance/receipt'


def validate_response(req, raw):
    require(type(raw) is bytes and 0 < len(raw) <= MAX_BYTES and raw.isascii())
    data = json.loads(raw, object_pairs_hook=unique)
    require(type(data) is dict and data == dict(req, result='committed',
        revision=str(int(req['expected_revision'])+1)))
    return raw


def handle_receipt(service, *, method, target, headers, body):
    token = validate_request(method=method, target=target, headers=headers, body=body,
                             expected_path=PATH)
    if isinstance(token, Response):
        return token
    try:
        req = parse_request(body)
    except Exception:
        return reject(400)
    try:
        return reply(200, validate_response(req, service.receipt(body, token)))
    except Exception:
        return reject(503)


class ReceiptTestService(FenceService):
    """Never execute edits or fences and never fall back to owner execution."""
    def __init__(self, issuer, *, connect, revocation_path, **settings):
        super().__init__(issuer, connect=connect, revocation_path=revocation_path,
                         restricted_execution=True, **settings)

    def settle(self, body, token):
        raise ReceiptUnconfirmed('attendance receipt outcome unconfirmed')

    def receipt(self, body, token):
        if not self._admissions.acquire(blocking=False):
            raise ReceiptUnconfirmed('attendance receipt outcome unconfirmed')
        try:
            with self._control:
                if self._closed or self._failed:
                    raise ReceiptUnconfirmed('attendance receipt outcome unconfirmed')
            return lookup(body, token, issuer=self._issuer, verify_jwt=self._verifier,
                          connect=self._connect, restricted_execution=True)
        finally:
            self._admissions.release()


class ReceiptTestHost(FenceHost):
    def __init__(self, service, **settings):
        if not isinstance(service, ReceiptTestService):
            raise ValueError('isolated receipt service required')
        super().__init__(service, **settings)

    def _run(self, deadline, method, target, headers, body):
        if time.monotonic() >= deadline:
            return reject(503)
        return handle_receipt(self._service, method=method, target=target,
                              headers=headers, body=body)

def handle_signed_receipt(service, *, method, target, headers, body):
    """Explicit signed mode. Never fall back to unsigned receipt handling."""
    token = validate_request(method=method, target=target, headers=headers, body=body,
                             expected_path=PATH)
    if isinstance(token, Response):
        return token
    try:
        req = parse_request(body)
    except Exception:
        return reject(400)
    try:
        raw, signature = service.signed_receipt(body, token)
        validate_response(req, raw)
        require(type(signature) is bytes and len(signature) == 384)
        envelope = json.dumps(dict(protocol='attendance-receipt-attestation-v1',
            receipt=base64.b64encode(raw).decode('ascii'),
            signature=base64.b64encode(signature).decode('ascii')),
            separators=(',', ':')).encode('ascii')
        require(0 < len(envelope) <= MAX_BYTES)
        return reply(200, envelope)
    except Exception:
        return reject(503)


class SignedReceiptTestService(ReceiptTestService):
    """Explicit lab-only signed composition, with no unsigned fallback."""
    def __init__(self, issuer, *, connect, revocation_path, attestor, **settings):
        require(isinstance(attestor, ReceiptAttestor))
        self._attestor = attestor
        super().__init__(issuer, connect=connect, revocation_path=revocation_path, **settings)

    def receipt(self, body, token):
        raise ReceiptUnconfirmed('attendance receipt outcome unconfirmed')

    def signed_receipt(self, body, token):
        if not self._admissions.acquire(blocking=False):
            raise ReceiptUnconfirmed('attendance receipt outcome unconfirmed')
        try:
            with self._control:
                if self._closed or self._failed:
                    raise ReceiptUnconfirmed('attendance receipt outcome unconfirmed')
            return self._attestor.read(body, token, issuer=self._issuer,
                verify_jwt=self._verifier, connect=self._connect)
        finally:
            self._admissions.release()


class SignedReceiptTestHost(FenceHost):
    def __init__(self, service, **settings):
        if not isinstance(service, SignedReceiptTestService):
            raise ValueError('isolated signed receipt service required')
        super().__init__(service, **settings)

    def _run(self, deadline, method, target, headers, body):
        if time.monotonic() >= deadline:
            return reject(503)
        return handle_signed_receipt(self._service, method=method, target=target,
                                     headers=headers, body=body)
