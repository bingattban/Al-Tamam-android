"""Single-request ingress on an already handshaken server TLS socket.

No listener, certificate provisioning, proxy trust or network activation.
The caller must bound accepted sockets and TLS handshake time externally.
A monotonic I/O deadline cannot terminate an admitted database operation;
the process supervisor must enforce hard worker deadlines separately.
"""
import re
import ssl
import time
from http import HTTPStatus

from fence_gateway import MAX_BYTES
from fence_http_boundary import PATH, HEADER_NAME, MAX_HEADERS, MAX_HEADER_BYTES, Response, reject, reply

BLOCKED = frozenset(('transfer-encoding', 'content-encoding', 'expect',
                     'trailer', 'upgrade', 'proxy-authorization',
                     'x-http-method-override', 'x-original-url', 'x-rewrite-url',
                     'forwarded', 'x-forwarded-host', 'x-forwarded-proto'))
STATUSES = frozenset((200, 400, 401, 404, 405, 413, 415, 503))


class FrameRejected(Exception):
    def __init__(self, status=400):
        super().__init__('invalid HTTP frame')
        self.status = status


def _remaining(deadline):
    remaining = deadline - time.monotonic()
    if remaining <= 0:
        raise TimeoutError('I/O deadline expired')
    return remaining


def _recv(sock, size, deadline):
    sock.settimeout(_remaining(deadline))
    chunk = sock.recv(size)
    if not chunk:
        raise FrameRejected()
    return chunk


def read_frame(sock, *, authority, deadline, expected_path=PATH):
    """Parse a single strict HTTP/1.1 frame; never normalize duplicates."""
    data = bytearray()
    while True:
        end = data.find(b'\r\n\r\n')
        if end >= 0:
            break
        if len(data) >= MAX_HEADER_BYTES:
            raise FrameRejected(413)
        data.extend(_recv(sock, min(4096, MAX_HEADER_BYTES-len(data)), deadline))
    if end + 4 > MAX_HEADER_BYTES:
        raise FrameRejected(413)
    try:
        lines = bytes(data[:end]).decode('ascii').split('\r\n')
    except UnicodeError:
        raise FrameRejected() from None
    request = lines[0].split(' ')
    if len(request) != 3 or request[2] != 'HTTP/1.1':
        raise FrameRejected()
    method, target, _ = request
    if method != 'POST':
        raise FrameRejected(405)
    if expected_path not in (PATH, '/v1/attendance/edit', '/v1/attendance/receipt') or target != expected_path:
        raise FrameRejected(404)
    if len(lines)-1 > MAX_HEADERS:
        raise FrameRejected()
    headers = []
    values = {}
    for line in lines[1:]:
        name, sep, value = line.partition(':')
        if (not sep or not HEADER_NAME.fullmatch(name) or
                any(ord(c) < 32 or ord(c) > 126 for c in value)):
            raise FrameRejected()
        key = name.lower()
        if key in values or key in BLOCKED:
            raise FrameRejected()
        value = value.strip(' ')
        values[key] = value
        headers.append((name, value))
    if values.get('host','').lower() != authority.lower():
        raise FrameRejected()
    length = values.get('content-length','')
    if not re.fullmatch(r'[1-9][0-9]{0,3}', length):
        raise FrameRejected()
    length = int(length)
    if length > MAX_BYTES:
        raise FrameRejected(413)
    body = bytearray(data[end+4:])
    if len(body) > length:
        # Never dispatch a buffered second request or extra bytes.
        raise FrameRejected()
    while len(body) < length:
        body.extend(_recv(sock, length-len(body), deadline))
    _remaining(deadline)
    return dict(method=method, target=target, headers=tuple(headers), body=bytes(body))


def _send(sock, response, deadline):
    if (not isinstance(response, Response) or response.status not in STATUSES or
            type(response.body) is not bytes or not 0 < len(response.body) <= MAX_BYTES or
            not response.body.isascii()):
        response = reject(503)
    # Never trust response header strings from an injected handler.
    response = reply(response.status, response.body) if response.status == 200 else reject(response.status)
    head = 'HTTP/1.1 %d %s\r\n' % (response.status, HTTPStatus(response.status).phrase)
    head += ''.join('%s: %s\r\n' % pair for pair in response.headers)
    head += 'Connection: close\r\n\r\n'
    sock.settimeout(_remaining(deadline))
    sock.sendall(head.encode('ascii') + response.body)


def serve_one(sock, runtime, *, authority, timeout_ms=30000, expected_path=PATH):
    """Consume and close a trusted handshaken TLS socket, exactly once.

    Never attempt cleartext fallback or retry an uncertain operation. Late
    responses are discarded. Trusted caller owns admission and TLS policy.
    """
    try:
        if (not isinstance(sock, ssl.SSLSocket) or not sock.server_side or
                sock.version() not in ('TLSv1.2','TLSv1.3') or
                sock.selected_alpn_protocol() not in (None,'http/1.1') or
                type(authority) is not str or not 1 <= len(authority) <= 253 or
                not re.fullmatch(r'[A-Za-z0-9][A-Za-z0-9.-]*[A-Za-z0-9]', authority) or
                type(timeout_ms) is not int or not 10 <= timeout_ms <= 60000):
            return
        deadline = time.monotonic() + timeout_ms / 1000
        try:
            frame = read_frame(sock, authority=authority, deadline=deadline, expected_path=expected_path)
        except FrameRejected as exc:
            _send(sock, reject(exc.status), deadline)
            return
        try:
            response = runtime.request(**frame)
        except Exception:
            response = reject(503)
        _send(sock, response, deadline)
    except (OSError, ValueError):
        # No error disclosure, no second response, no transaction inference.
        pass
    finally:
        sock.close()
