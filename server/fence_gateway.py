"""Isolated DB-API reference gateway, not an HTTP server or JWT verifier.
Trusted service injects a real JWT verifier and fresh private PostgreSQL connection.
No client claims, deployment, secrets or retries. Reply only after successful COMMIT.
"""
import hashlib
import json
import re
from datetime import date
from uuid import UUID

MAX_BYTES = 4096
COMMON = frozenset('protocol request_id session_id organization_id actor_user_id employee_id official_date operation_id content_digest expected_revision'.split())
OVERRIDE = frozenset('original_session_id ticket_id status_id base_revision'.split())
IDENTITY = COMMON - {'protocol', 'request_id', 'session_id'}
NORMAL_SQL = 'select at_private.fence_attendance_operation(%s::uuid,%s::jsonb,%s::text,%s::uuid,%s::date,%s::bigint,%s::text,%s::text)'
OVERRIDE_SQL = 'select at_private.fence_confirmed_override(%s::uuid,%s::jsonb,%s::text,%s::uuid,%s::uuid,%s::uuid,%s::date,%s::uuid,%s::bigint,%s::text)'
RESTRICTED_NORMAL_SQL = NORMAL_SQL.replace('at_private.fence_attendance_operation','at_pilot_exec.fence_normal')
RESTRICTED_OVERRIDE_SQL = OVERRIDE_SQL.replace('at_private.fence_confirmed_override','at_pilot_exec.fence_override').replace('%s::text)','%s::text,%s::bigint)')
# The fence function holds the exact ticket row lock until commit.
TICKET_SQL = ('select base_revision from at_private.attendance_edit_tickets '
              'where id=%s::uuid and organization_id=%s::uuid and actor_user_id=%s::uuid and session_id=%s::uuid')

# Explicit transaction-local policy; never accept a client-supplied setting.
TRANSACTION_POLICY = (
    'SET LOCAL lock_timeout = 5000',
    'SET LOCAL statement_timeout = 15000',
    'SET LOCAL idle_in_transaction_session_timeout = 15000',
    'SET LOCAL synchronous_commit = on',
)
DURABILITY_SQL = ("select pg_catalog.current_setting('fsync') = 'on' and "
                  "pg_catalog.current_setting('full_page_writes') = 'on'")


class GatewayRejected(Exception):
    """Inconclusive, never evidence of rollback."""


def require(condition):
    if not condition:
        raise GatewayRejected('fence outcome unconfirmed')


def unique(pairs):
    result = {}
    for key, value in pairs:
        require(key not in result)
        result[key] = value
    return result


def canonical_uuid(value):
    require(str(UUID(value)) == value and UUID(value).int != 0)


def revision(value):
    require(re.fullmatch(r'0|[1-9][0-9]{0,18}', value))
    number = int(value)
    require(number < 9223372036854775807)
    return number


def digest(*fields):
    h = hashlib.sha256()
    for field in fields:
        data = field.encode('utf-8')
        h.update(len(data).to_bytes(4, 'big'))
        h.update(data)
    return h.hexdigest()


def parse_request(body):
    require(type(body) is bytes and 0 < len(body) <= MAX_BYTES and body.isascii() and b'\\' not in body)
    req = json.loads(body, object_pairs_hook=unique)
    require(type(req) is dict and all(type(v) is str and len(v) <= 256 and
            all(32 <= ord(c) <= 126 for c in v) for v in req.values()))
    override = req.get('protocol') == 'attendance-override-fence-v1'
    require(override or req.get('protocol') == 'attendance-fence-v1')
    require(req.keys() == COMMON | {'action'} | (OVERRIDE if override else set()))
    require(req['action'] == 'fence')
    for key in ('request_id', 'session_id', 'organization_id', 'actor_user_id', 'employee_id'):
        canonical_uuid(req[key])
    require(date.fromisoformat(req['official_date']).isoformat() == req['official_date'])
    expected = revision(req['expected_revision'])
    require(re.fullmatch('[0-9a-f]{64}', req['content_digest']))
    require(req['operation_id'] == digest('attendance-sync-v1', req['organization_id'], req['employee_id'], req['official_date'], req['expected_revision'], req['content_digest']))
    if override:
        for key in ('original_session_id', 'ticket_id', 'status_id'):
            canonical_uuid(req[key])
        require(revision(req['base_revision']) < expected)
        require(req['content_digest'] == digest('attendance-status-v1', req['status_id']))
    return req, override


def map_result(req, override, result):
    require(type(result) is dict)
    extra = {'ticket_id', 'original_session_id'} if override else set()
    require(all(result.get(key) == req[key] for key in extra))
    outcome = result.get('result')
    if outcome == 'fenced':
        require(result.keys() == IDENTITY | {'result'} | extra)
        evidence = result
    elif outcome == 'committed':
        require(result.keys() == {'result', 'receipt'} | extra)
        evidence = result['receipt']
        require(type(evidence) is dict and evidence.keys() == IDENTITY | {'revision'})
        require(evidence['revision'] == str(int(req['expected_revision']) + 1))
    else:
        raise GatewayRejected('fence outcome unconfirmed')
    require(all(evidence.get(key) == req[key] for key in IDENTITY))
    reply = {key: value for key, value in req.items() if key != 'action'}
    reply['result'] = outcome
    if outcome == 'committed':
        reply['revision'] = evidence['revision']
    data = json.dumps(reply, ensure_ascii=True, separators=(',', ':')).encode('ascii')
    require(len(data) <= MAX_BYTES)
    return data


def settle(body, token, *, issuer, verify_jwt, connect, restricted_execution=False):
    """verify_jwt(token, issuer) MUST authenticate cryptographically and return
    verified claims or raise. connect() MUST return a fresh, private, non-autocommit
    PostgreSQL DB-API connection with JSONB decoded as dict. Never inject these
    dependencies from HTTP input. Enforces local WAL flush and DB execution
    timeouts; still requires trusted connection establishment, cluster storage,
    and an outer request deadline. Real authentication and HTTPS are not included.
    """
    connection = None
    try:
        # Trusted composition only. Never select the backend from request data.
        require(type(restricted_execution) is bool)
        req, override = parse_request(body)
        require(isinstance(issuer, str) and re.fullmatch(r'https://[A-Za-z0-9.-]+/auth/v1', issuer))
        require(isinstance(token, str) and 0 < len(token) <= 32768)
        claims = verify_jwt(token, issuer)
        require(type(claims) is dict and claims.get('iss') == issuer and
                claims.get('sub') == req['actor_user_id'] and claims.get('session_id') == req['session_id'] and
                claims.get('role') == 'authenticated' and claims.get('is_anonymous') is False)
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
            # A successful COMMIT on an unsafe cluster is not sufficient evidence.
            policy = cursor.fetchone()
            require(policy is not None and len(policy) == 1 and policy[0] is True)
            prefix = (req['organization_id'], claims_json, issuer)
            tail = (req['employee_id'], req['official_date'])
            expected = int(req['expected_revision'])
            if override:
                args = prefix + (req['ticket_id'], req['original_session_id']) + tail + (req['status_id'], expected, req['operation_id'])
                if restricted_execution:
                    # Restricted wrapper checks the exact locked ticket base
                    # before returning; no direct ticket table read by login.
                    cursor.execute(RESTRICTED_OVERRIDE_SQL, args + (int(req['base_revision']),))
                else:
                    cursor.execute(OVERRIDE_SQL, args)
            else:
                cursor.execute(RESTRICTED_NORMAL_SQL if restricted_execution else NORMAL_SQL,
                               prefix + tail + (expected, req['content_digest'], req['operation_id']))
            row = cursor.fetchone()
            require(row is not None and len(row) == 1)
            reply = map_result(req, override, row[0])
            if override and not restricted_execution:
                cursor.execute(TICKET_SQL, (req['ticket_id'], req['organization_id'], req['actor_user_id'], req['original_session_id']))
                row = cursor.fetchone()
                require(row is not None and len(row) == 1 and type(row[0]) is int and row[0] == int(req['base_revision']))
        finally:
            cursor.close()
        connection.commit()
        connection.close()
        connection = None
        return reply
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
        raise GatewayRejected('fence outcome unconfirmed') from None
