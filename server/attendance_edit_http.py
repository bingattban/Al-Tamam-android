"""Isolated edit-only HTTP/TLS composition for the disposable integration suite.

No production listener, provisioning, credentials or automatic activation.
Use the existing bounded host, verifier, key journal and TLS framing. This
module is deliberately excluded from the existing fence-only host bundle.
"""
import json
import time

from attendance_edit_gateway import (EditUnconfirmed, parse_request, execute_edit,
    numeric_revision, state)
from fence_gateway import canonical_uuid, revision, require, unique, MAX_BYTES
from fence_http_boundary import Response, validate_request, reply, reject
from fence_host import FenceHost
from fence_service import FenceService

PATH = '/v1/attendance/edit'


def validate_response(req, raw):
    require(type(raw) is bytes and 0 < len(raw) <= MAX_BYTES and raw.isascii())
    data = json.loads(raw, object_pairs_hook=unique)
    require(type(data) is dict and all(data.get(k) == v for k, v in req.items()))
    outcome = data.get('result')
    if req['action'] == 'begin':
        require(outcome == 'opened' and data.keys() == req.keys() |
                {'result','ticket_id','revision','current_status_id'})
        canonical_uuid(data['ticket_id'])
        state(data['current_status_id'], revision(data['revision']))
    elif outcome == 'committed':
        require(data.keys() == req.keys() | {'result','revision'}
                and data['revision'] == str(int(req['expected_revision'])+1))
    else:
        require(outcome == 'conflict' and data.keys() == req.keys() |
                {'result','revision','current_status_id','previous_role','operation_label','can_override'})
        rev = revision(data['revision'])
        require(rev > int(req['expected_revision']))
        state(data['current_status_id'], rev)
        role, allowed, label = data['previous_role'], data['can_override'], data['operation_label']
        require(role is None or role in ('super_admin','admin','supervisor'))
        require(type(allowed) is bool and (not allowed or role is not None))
        require(type(label) is str and 0 < len(label) <= 1024 and
                not any(ord(c)<32 or ord(c)==127 for c in label))
    return raw


def handle_edit(service, *, method, target, headers, body):
    token = validate_request(method=method, target=target, headers=headers, body=body,
                             expected_path=PATH)
    if isinstance(token, Response):
        return token
    try:
        req = parse_request(body)
    except Exception:
        return reject(400)
    try:
        return reply(200, validate_response(req, service.edit(body, token)))
    except Exception:
        # Ambiguous errors do not confirm rollback or permit automatic resend.
        return reject(503)


class EditTestService(FenceService):
    """Explicit isolated composition: always restricted, never owner fallback."""
    def __init__(self, issuer, *, connect, revocation_path, **settings):
        super().__init__(issuer, connect=connect, revocation_path=revocation_path,
                         restricted_execution=True, **settings)

    def settle(self, body, token):
        # Never accept fence operations via the edit-only service.
        raise EditUnconfirmed('attendance edit outcome unconfirmed')

    def edit(self, body, token):
        if not self._admissions.acquire(blocking=False):
            raise EditUnconfirmed('attendance edit outcome unconfirmed')
        try:
            with self._control:
                if self._closed or self._failed:
                    raise EditUnconfirmed('attendance edit outcome unconfirmed')
            return execute_edit(body, token, issuer=self._issuer,
                                verify_jwt=self._verifier, connect=self._connect,
                                restricted_execution=True)
        finally:
            self._admissions.release()


class EditTestHost(FenceHost):
    """Reuse worker retention, timeout and drain semantics without new listener."""
    def __init__(self, service, **settings):
        if not isinstance(service, EditTestService):
            raise ValueError('isolated edit service required')
        super().__init__(service, **settings)

    def _run(self, deadline, method, target, headers, body):
        if time.monotonic() >= deadline:
            return reject(503)
        return handle_edit(self._service, method=method, target=target,
                           headers=headers, body=body)
