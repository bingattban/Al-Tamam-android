"""Owner-reference edit transaction adapter; disposable integration only.

Uses the existing edit-ticket and receipt functions, never legacy dispatch or
direct attendance writes. Restricted execution is an explicit disposable fixture
mode, not a deployed HTTP endpoint or hosted installation plan. The injected verifier must authenticate the JWT, and the connection
must be a trusted fresh private non-autocommit DB-API connection. No retries.
"""
import json
import re
from datetime import date

from fence_gateway import (MAX_BYTES, TRANSACTION_POLICY, DURABILITY_SQL,
                           canonical_uuid, digest, revision, require, unique)

PROTOCOL = 'attendance-edit-v1'
COMMON = frozenset('protocol action request_id session_id organization_id actor_user_id employee_id official_date'.split())
SUBMIT = frozenset('ticket_id status_id expected_revision content_digest operation_id'.split())
BEGIN_SQL = 'select at_private.begin_attendance_edit(%s::uuid,%s::jsonb,%s::text,%s::uuid,%s::date)'
TICKET_SQL = ('select base_revision from at_private.attendance_edit_tickets '
              'where id=%s::uuid and organization_id=%s::uuid and actor_user_id=%s::uuid '
              'and session_id=%s::uuid and employee_id=%s::uuid and official_date=%s::date')
SUBMIT_SQL = 'select at_private.submit_attendance_edit(%s::uuid,%s::jsonb,%s::text,%s::uuid,%s::uuid)'
RECEIPT_SQL = 'select at_private.lookup_attendance_receipt(%s::uuid,%s::jsonb,%s::text,%s::uuid,%s::date,%s::bigint,%s::text,%s::text)'
RESTRICTED_BEGIN_SQL = BEGIN_SQL.replace('at_private.begin_attendance_edit','at_pilot_exec.edit_begin')
RESTRICTED_SUBMIT_SQL = ('select at_pilot_exec.edit_submit(%s::uuid,%s::jsonb,%s::text,%s::uuid,%s::date,'
                         '%s::uuid,%s::uuid,%s::bigint,%s::text,%s::text)')


class EditUnconfirmed(Exception):
    """No final evidence; never a proof of rollback or permission to retry."""


def parse_request(body):
    require(type(body) is bytes and 0 < len(body) <= MAX_BYTES and body.isascii() and b'\\' not in body)
    req = json.loads(body, object_pairs_hook=unique)
    require(type(req) is dict and all(type(v) is str and len(v) <= 256 and
            all(32 <= ord(c) <= 126 for c in v) for v in req.values()))
    require(req.get('protocol') == PROTOCOL and req.get('action') in ('begin', 'submit'))
    submitting = req['action'] == 'submit'
    require(req.keys() == COMMON | (SUBMIT if submitting else set()))
    for key in ('request_id','session_id','organization_id','actor_user_id','employee_id'):
        canonical_uuid(req[key])
    require(date.fromisoformat(req['official_date']).isoformat() == req['official_date'])
    if submitting:
        for key in ('ticket_id', 'status_id'):
            canonical_uuid(req[key])
        revision(req['expected_revision'])
        require(req['content_digest'] == digest('attendance-status-v1', req['status_id']))
        require(req['operation_id'] == digest('attendance-sync-v1', req['organization_id'],
            req['employee_id'], req['official_date'], req['expected_revision'], req['content_digest']))
    return req


def numeric_revision(value):
    require(type(value) is int and 0 <= value < 9223372036854775807)
    return value


def state(value, rev):
    if rev == 0:
        require(value is None)
    else:
        require(type(value) is str)
        canonical_uuid(value)


def one(cursor):
    row = cursor.fetchone()
    require(row is not None and len(row) == 1)
    return row[0]


def begin_result(req, result):
    require(type(result) is dict and result.keys() == {'ticket_id','revision','status_id'})
    canonical_uuid(result['ticket_id'])
    rev = numeric_revision(result['revision'])
    state(result['status_id'], rev)
    return dict(req, result='opened', ticket_id=result['ticket_id'],
                revision=str(rev), current_status_id=result['status_id'])


def submit_result(req, result, read_receipt):
    require(type(result) is dict)
    base = int(req['expected_revision'])
    if result.get('result') == 'committed':
        require(result.keys() == {'result','revision','status_id'})
        require(type(result['revision']) is int and result['revision'] == base + 1
                and result['status_id'] == req['status_id'])
        receipt = read_receipt()
        keys = ('organization_id','actor_user_id','employee_id','official_date','operation_id',
                'content_digest','expected_revision')
        expected = {key: req[key] for key in keys}
        expected['revision'] = str(base + 1)
        require(type(receipt) is dict and receipt == expected)
        return dict(req, result='committed', revision=str(base + 1))
    require(result.get('result') == 'conflict' and result.keys() ==
            {'result','ticket_id','revision','status_id','previous_role','operation_label','can_override'})
    require(result['ticket_id'] == req['ticket_id'])
    rev = numeric_revision(result['revision'])
    require(rev > base)
    state(result['status_id'], rev)
    role, label, allowed = result['previous_role'], result['operation_label'], result['can_override']
    require(role is None or role in ('super_admin','admin','supervisor'))
    require(type(allowed) is bool and (not allowed or role is not None))
    require(type(label) is str and 0 < len(label) <= 1024 and not any(ord(c)<32 or ord(c)==127 for c in label))
    # Report existing SQL policy; this adapter does not accept confirmation.
    return dict(req, result='conflict', revision=str(rev), current_status_id=result['status_id'],
                previous_role=role, operation_label=label, can_override=allowed)


def execute_edit(body, token, *, issuer, verify_jwt, connect, restricted_execution=False):
    connection = None
    try:
        require(type(restricted_execution) is bool)
        req = parse_request(body)
        require(type(issuer) is str and re.fullmatch(r'https://[A-Za-z0-9.-]+/auth/v1', issuer))
        require(type(token) is str and 0 < len(token) <= 32768)
        claims = verify_jwt(token, issuer)
        require(type(claims) is dict and claims.get('iss') == issuer and
                claims.get('sub') == req['actor_user_id'] and claims.get('session_id') == req['session_id']
                and claims.get('role') == 'authenticated' and claims.get('is_anonymous') is False)
        claims_json = json.dumps(claims, allow_nan=False, separators=(',', ':'))
        require(len(claims_json.encode('utf-8')) <= 32768)
        connection = connect()
        require(connection.autocommit is False)
        cursor = connection.cursor()
        try:
            cursor.execute('SET TRANSACTION ISOLATION LEVEL READ COMMITTED')
            for setting in TRANSACTION_POLICY:
                cursor.execute(setting)
            cursor.execute(DURABILITY_SQL)
            require(one(cursor) is True)
            prefix = (req['organization_id'], claims_json, issuer)
            if req['action'] == 'begin':
                cursor.execute(RESTRICTED_BEGIN_SQL if restricted_execution else BEGIN_SQL,
                               prefix + (req['employee_id'], req['official_date']))
                reply = begin_result(req, one(cursor))
            elif restricted_execution:
                cursor.execute(RESTRICTED_SUBMIT_SQL, prefix + (req['employee_id'], req['official_date'],
                    req['ticket_id'], req['status_id'], int(req['expected_revision']),
                    req['content_digest'], req['operation_id']))
                wrapped = one(cursor)
                require(type(wrapped) is dict and wrapped.keys() == {'edit', 'receipt'})
                edit = wrapped['edit']
                require(type(edit) is dict)
                if edit.get('result') != 'committed':
                    require(wrapped['receipt'] is None)
                reply = submit_result(req, edit, lambda: wrapped['receipt'])
            else:
                ticket_args = (req['ticket_id'], req['organization_id'], req['actor_user_id'],
                    req['session_id'], req['employee_id'], req['official_date'])
                # The SQL edit function locks and revalidates the ticket. Check
                # the exact immutable-in-practice identity on both boundaries.
                cursor.execute(TICKET_SQL, ticket_args)
                require(numeric_revision(one(cursor)) == int(req['expected_revision']))
                cursor.execute(SUBMIT_SQL, prefix + (req['ticket_id'], req['status_id']))
                result = one(cursor)
                def read_receipt():
                    cursor.execute(RECEIPT_SQL, prefix + (req['employee_id'], req['official_date'],
                        int(req['expected_revision']), req['content_digest'], req['operation_id']))
                    return one(cursor)
                reply = submit_result(req, result, read_receipt)
                cursor.execute(TICKET_SQL, ticket_args)
                require(numeric_revision(one(cursor)) == int(req['expected_revision']))
            data = json.dumps(reply, ensure_ascii=True, separators=(',', ':')).encode('ascii')
            require(0 < len(data) <= MAX_BYTES)
        finally:
            cursor.close()
        connection.commit()
        connection.close()
        connection = None
        return data
    except Exception:
        if connection is not None:
            try:
                connection.rollback()
            except Exception:
                pass
            try:
                connection.close()
            except Exception:
                pass
        raise EditUnconfirmed('attendance edit outcome unconfirmed') from None
