"""Disconnected HTTP message boundary for the existing attendance fence service.

A future trusted HTTPS host must enforce TLS, raw header/framing validation,
body/worker limits and a hard request deadline BEFORE invoking this adapter.
No listener, network, database configuration, logging, or deployment here.
"""
import re
from dataclasses import dataclass

from fence_gateway import MAX_BYTES, parse_request

PATH = '/v1/attendance/fence'
MAX_TOKEN = 32768
MAX_HEADERS = 64
MAX_HEADER_BYTES = 65536
TOKEN = re.compile(r'Bearer ([A-Za-z0-9_-]+\.[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+)')
HEADER_NAME = re.compile(r"[!#$%&'*+\-.^_\x60|~0-9A-Za-z]+")


@dataclass(frozen=True)
class Response:
    status: int
    headers: tuple
    body: bytes


def reply(status, body):
    return Response(status, (('Content-Type', 'application/json'),
                             ('Content-Length', str(len(body))),
                             ('Cache-Control', 'no-store'),
                             ('X-Content-Type-Options', 'nosniff')), body)


def reject(status):
    # Every rejection, including deadline/commit uncertainty, is inconclusive.
    return reply(status, b'{"error":"fence outcome unconfirmed"}')


def validate_request(*, method, target, headers, body, expected_path):
    """Shared raw HTTP validation. expected_path is a fixed trusted route."""
    if type(target) is not str or target != expected_path:
        return reject(404)
    if type(method) is not str or method != 'POST':
        return reject(405)
    if type(headers) not in (tuple, list) or len(headers) > MAX_HEADERS:
        return reject(400)
    values = {}
    total = 0
    for item in headers:
        if type(item) not in (tuple, list) or len(item) != 2:
            return reject(400)
        name, value = item
        if (type(name) is not str or type(value) is not str or not name.isascii() or
                not value.isascii() or not HEADER_NAME.fullmatch(name) or
                any(ord(c) < 32 or ord(c) > 126 for c in value)):
            return reject(400)
        total += len(name) + len(value)
        key = name.lower()
        # Reject duplicate headers, ambiguous body framing and alternate credentials.
        if total > MAX_HEADER_BYTES or key in values or key in (
                'transfer-encoding', 'content-encoding', 'expect', 'trailer', 'upgrade',
                'proxy-authorization', 'x-http-method-override', 'x-original-url', 'x-rewrite-url'):
            return reject(400)
        values[key] = value
    content_type = values.get('content-type', '')
    if not re.fullmatch(r'application/json(?:; *charset=utf-8)?', content_type, re.IGNORECASE):
        return reject(415)
    length = values.get('content-length', '')
    if not re.fullmatch(r'[1-9][0-9]{0,3}', length):
        return reject(400)
    if int(length) > MAX_BYTES:
        return reject(413)
    if type(body) is not bytes or len(body) != int(length):
        return reject(400)
    auth = values.get('authorization', '')
    if len(auth) > MAX_TOKEN + 7:
        return reject(401)
    match = TOKEN.fullmatch(auth)
    if match is None:
        return reject(401)
    return match.group(1)


def handle_request(service, *, method, target, headers, body):
    """Original fence-only boundary; no automatic retry or caller-selected service."""
    token = validate_request(method=method, target=target, headers=headers, body=body,
                             expected_path=PATH)
    if isinstance(token, Response):
        return token
    try:
        # Validate wire schema before even calling the trusted service.
        parse_request(body)
    except Exception:
        return reject(400)
    try:
        result = service.settle(body, token)
        # Recheck the response contract without treating an opaque error as rollback.
        if type(result) is not bytes or not 0 < len(result) <= MAX_BYTES or not result.isascii():
            return reject(503)
        import json
        from fence_gateway import unique
        request, override = parse_request(body)
        response = json.loads(result, object_pairs_hook=unique)
        expected = {key: value for key, value in request.items() if key != 'action'}
        if type(response) is not dict or response.get('result') not in ('fenced', 'committed'):
            return reject(503)
        expected['result'] = response['result']
        if response['result'] == 'committed':
            expected['revision'] = str(int(request['expected_revision']) + 1)
        if response != expected:
            return reject(503)
        return reply(200, result)
    except Exception:
        # Never expose exception text, request body, credentials or stack trace.
        return reject(503)
