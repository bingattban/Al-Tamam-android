"""Disposable read-only receipt reference adapter, not a hosted service.

Uses the existing private receipt function, with a trusted verifier and
fresh private connection. No write, fence, retry, or public role grants.
"""
import json
import re
from datetime import date

from fence_gateway import (COMMON, IDENTITY, MAX_BYTES, TRANSACTION_POLICY,
    DURABILITY_SQL, canonical_uuid, revision, require, unique, digest)
from attendance_edit_gateway import RECEIPT_SQL, one

PROTOCOL = 'attendance-receipt-v1'
RESTRICTED_RECEIPT_SQL = RECEIPT_SQL.replace('at_private.lookup_attendance_receipt', 'at_pilot_exec.receipt_lookup')


class ReceiptUnconfirmed(Exception):
    """No verified receipt; never proof of rollback."""


def parse_request(body):
    require(type(body) is bytes and 0 < len(body) <= MAX_BYTES
            and body.isascii() and b'\\' not in body)
    req = json.loads(body, object_pairs_hook=unique)
    require(type(req) is dict and req.keys() == COMMON | {'action'}
            and all(type(v) is str and len(v) <= 256 and
                    all(32 <= ord(c) <= 126 for c in v) for v in req.values()))
    require(req['protocol'] == PROTOCOL and req['action'] == 'lookup')
    for field in ('request_id','session_id','organization_id','actor_user_id','employee_id'):
        canonical_uuid(req[field])
    require(date.fromisoformat(req['official_date']).isoformat() == req['official_date'])
    revision(req['expected_revision'])
    require(re.fullmatch('[0-9a-f]{64}', req['content_digest']))
    require(req['operation_id'] == digest('attendance-sync-v1', req['organization_id'],
        req['employee_id'], req['official_date'], req['expected_revision'], req['content_digest']))
    return req


def map_receipt(req, receipt):
    # Missing/denied/foreign results are not distinguished by the public contract.
    require(type(receipt) is dict and receipt.keys() == IDENTITY | {'revision'})
    require(all(receipt[k] == req[k] for k in IDENTITY))
    require(receipt['revision'] == str(int(req['expected_revision']) + 1))
    reply = dict(req, result='committed', revision=receipt['revision'])
    data = json.dumps(reply, ensure_ascii=True, separators=(',', ':')).encode('ascii')
    require(0 < len(data) <= MAX_BYTES)
    return data


def lookup(body, token, *, issuer, verify_jwt, connect, restricted_execution=False):
    """Disposable integration only. Mode selected by trusted composition, never request input."""
    connection = None
    try:
        require(type(restricted_execution) is bool)
        req = parse_request(body)
        require(type(issuer) is str and re.fullmatch(r'https://[A-Za-z0-9.-]+/auth/v1', issuer))
        require(type(token) is str and 0 < len(token) <= 32768)
        claims = verify_jwt(token, issuer)
        require(type(claims) is dict and claims.get('iss') == issuer
                and claims.get('sub') == req['actor_user_id']
                and claims.get('session_id') == req['session_id']
                and claims.get('role') == 'authenticated'
                and claims.get('is_anonymous') is False)
        claims_json = json.dumps(claims, allow_nan=False, separators=(',', ':'))
        require(len(claims_json.encode('utf-8')) <= 32768)
        connection = connect()
        require(connection.autocommit is False)
        cursor = connection.cursor()
        try:
            # Existing authorization uses SELECT FOR SHARE row locks. PostgreSQL
            # READ ONLY forbids these; the logical read-only contract is enforced
            # by the fixed receipt function, not a transaction mode.
            cursor.execute('SET TRANSACTION ISOLATION LEVEL READ COMMITTED')
            for setting in TRANSACTION_POLICY:
                cursor.execute(setting)
            cursor.execute(DURABILITY_SQL)
            require(one(cursor) is True)
            cursor.execute(RESTRICTED_RECEIPT_SQL if restricted_execution else RECEIPT_SQL,
                (req['organization_id'], claims_json, issuer,
                req['employee_id'], req['official_date'], int(req['expected_revision']),
                req['content_digest'], req['operation_id']))
            data = map_receipt(req, one(cursor))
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
        raise ReceiptUnconfirmed('attendance receipt outcome unconfirmed') from None
