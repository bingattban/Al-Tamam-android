"""Explicit synthetic staging account session lifecycle acceptance.

Creates and revokes ONE test Auth session, not application data. Never run
against production; use a reviewed private fixture and an external timeout.
No automatic retries, token logging or administrative credentials.
"""
import argparse
import getpass
import http.client
import json
from pathlib import Path
import re
import ssl
import sys
import time
from urllib.parse import urlencode

sys.path.insert(0, str(Path(__file__).resolve().parent))

from cloud_pilot_auth_read_review import (decode, get_json, validate, verify as review_reads)
from cloud_pilot_bootstrap import private_bytes
from cloud_pilot_plan import require
from jwks_https import HttpsJwksSource, safe_tls_environment
from jwt_verifier import MAX_TOKEN, RotatingJwtVerifier

PASSWORD = '/auth/v1/token?grant_type=password'
REFRESH = '/auth/v1/token?grant_type=refresh_token'
LOGOUT = '/auth/v1/logout?scope=local'
MAX_BODY = 256 * 1024


def post(host, path, *, key, fields=None, token=None):
    require(path in (PASSWORD, REFRESH, LOGOUT))
    require(safe_tls_environment())
    context = ssl.create_default_context(purpose=ssl.Purpose.SERVER_AUTH)
    context.minimum_version = ssl.TLSVersion.TLSv1_2
    require(context.check_hostname and context.verify_mode == ssl.CERT_REQUIRED
            and context.keylog_filename is None and safe_tls_environment())
    headers = {'apikey': key, 'Accept': 'application/json',
               'Accept-Encoding': 'identity', 'Cache-Control': 'no-cache',
               'Connection': 'close'}
    if path == LOGOUT:
        require(fields is None and type(token) is str)
        headers['Authorization'] = 'Bearer ' + token
        body = b''
    else:
        require(token is None and type(fields) is dict)
        require(fields.keys() == ({'email', 'password'} if path == PASSWORD else {'refresh_token'}))
        body = json.dumps(fields, ensure_ascii=True, separators=(',', ':')).encode('ascii')
        require(0 < len(body) <= MAX_BODY)
        headers['Content-Type'] = 'application/json'
    headers['Content-Length'] = str(len(body))
    connection = http.client.HTTPSConnection(host, port=443, context=context, timeout=8)
    response = None
    try:
        connection.request('POST', path, body=body, headers=headers)
        response = connection.getresponse()
        if response.status == 204:
            require(path == LOGOUT and response.read(1) == b'')
            return 204, None
        require(response.status in (200, 400, 401, 403))
        def single(name):
            values = response.headers.get_all(name, [])
            require(len(values) <= 1)
            return values[0] if values else None
        content = single('Content-Type')
        require(content is not None and re.fullmatch(
            r'application/json(?:\s*;\s*charset\s*=\s*(?:utf-8|"utf-8"))?\s*',
            content, re.IGNORECASE))
        encoding = single('Content-Encoding')
        require(encoding is None or encoding.lower().strip() == 'identity')
        transfer, length = single('Transfer-Encoding'), single('Content-Length')
        require((transfer is None) != (length is None))
        expected = None
        if length is not None:
            require(re.fullmatch(r'[0-9]{1,6}', length))
            expected = int(length)
            require(0 < expected <= MAX_BODY)
        else:
            require(transfer.lower().strip() == 'chunked' and response.chunked)
        data = response.read(MAX_BODY + 1)
        require(0 < len(data) <= MAX_BODY and (expected is None or len(data) == expected))
        value = decode(data)
        require(type(value) is dict)
        return response.status, value
    finally:
        try:
            if response is not None:
                response.close()
        finally:
            connection.close()


def identity(account, user_id, email):
    require(type(account) is dict and account.get('id') == user_id
            and account.get('email') == email
            and account.get('is_anonymous') is False
            and account.get('aud') == 'authenticated'
            and account.get('role') == 'authenticated')


def session(reply, *, fixture, email, issuer, verifier):
    status, value = reply
    require(status == 200 and type(value) is dict)
    access, refresh = value.get('access_token'), value.get('refresh_token')
    require(type(access) is str and 0 < len(access) <= MAX_TOKEN)
    require(type(refresh) is str and re.fullmatch(r'[!-~]{1,16384}', refresh))
    require(type(value.get('token_type')) is str and value['token_type'].lower() == 'bearer')
    require(type(value.get('expires_in')) is int and 0 < value['expires_in'] <= 86400)
    identity(value.get('user'), fixture['user_id'], email)
    claims = verifier(access, issuer)
    require(claims['sub'] == fixture['user_id'])
    return access, refresh, claims['session_id']


def validate_inputs(fixture, project_ref, email, password):
    validate(fixture, project_ref)
    require(fixture['membership_visible'] is True)
    require(type(email) is str and re.fullmatch(r'[a-z0-9]+(?:[._-][a-z0-9]+)*@bingattban\.com', email))
    name = email.split('@')[0]
    require(3 <= len(name) <= 64 and sum('a' <= c <= 'z' for c in name) >= 3)
    require(type(password) is str and 0 < len(password) <= 1024 and '\x00' not in password)


def revoked_reads(fixture, host, token, *, fetch, verifier, issuer, session_id):
    """Require empty RLS results for a still-verifiable revoked access token.

    A generic HTTP error, expired token or transport failure is not positive
    evidence that the database rejected an otherwise valid session context.
    """
    claims = verifier(token, issuer)
    require(claims['sub'] == fixture['user_id'] and claims['session_id'] == session_id)
    org = fixture['organization_id']
    requests = (
        ('at_memberships', 'organization_id,user_id,role,active',
         {'organization_id': org, 'user_id': fixture['user_id']}),
        ('at_employees', 'organization_id,id',
         {'organization_id': org, 'id': fixture['allowed_employee_id']}),
    )
    for table, columns, filters in requests:
        path = '/rest/v1/' + table + '?' + urlencode({
            'select': columns, **{k: 'eq.' + v for k, v in filters.items()}, 'limit': '2',
        })
        require(fetch(host, path, key=fixture['publishable_key'], token=token) == [])
    require(verifier(token, issuer) == claims)


def verify(fixture, project_ref, email, password, *, send=post, fetch=get_json,
           read_review=review_reads, verifier_factory=RotatingJwtVerifier,
           source_factory=HttpsJwksSource):
    validate_inputs(fixture, project_ref, email, password)
    host = project_ref + '.supabase.co'
    issuer = 'https://' + host + '/auth/v1'
    key = fixture['publishable_key']
    verifier = verifier_factory(issuer)
    verifier.refresh(source_factory(issuer))
    active = None
    logout_attempted = False

    def check_reads(access):
        identity(fetch(host, '/auth/v1/user', key=key, token=access),
                 fixture['user_id'], email)
        read_review(fixture, project_ref, access)

    try:
        access, refresh, session_id = session(
            send(host, PASSWORD, key=key, fields={'email': email, 'password': password}),
            fixture=fixture, email=email, issuer=issuer, verifier=verifier)
        active = access
        check_reads(access)
        new_access, new_refresh, new_session_id = session(
            send(host, REFRESH, key=key, fields={'refresh_token': refresh}),
            fixture=fixture, email=email, issuer=issuer, verifier=verifier)
        require(new_session_id == session_id)
        active = new_access
        require(new_refresh != refresh)
        check_reads(new_access)
        logout_attempted = True
        require(send(host, LOGOUT, key=key, token=new_access) == (204, None))
        active = None
        # One intentional negative request, not a retry of a failed refresh.
        status, body = send(host, REFRESH, key=key, fields={'refresh_token': new_refresh})
        require(status in (400, 401, 403) and type(body) is dict
                and body.get('code') in ('refresh_token_not_found', 'refresh_token_already_used',
                                         'session_not_found', 'session_expired'))
        require('access_token' not in body and 'refresh_token' not in body)
        # Both previously accepted access tokens must now lose database visibility.
        for revoked in (access, new_access):
            revoked_reads(fixture, host, revoked, fetch=fetch, verifier=verifier,
                          issuer=issuer, session_id=session_id)
    finally:
        if active is not None and not logout_attempted:
            # Only a verified session may be cleaned up. No second logout attempt.
            try:
                send(host, LOGOUT, key=key, token=active)
            except Exception:
                pass


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--staging-project-ref', required=True)
    parser.add_argument('--private-directory', required=True)
    parser.add_argument('--confirm-create-and-revoke-test-session', action='store_true', required=True)
    args = parser.parse_args(argv)
    try:
        fixture = decode(private_bytes(args.private_directory, 'auth-read-review.json', 16384))
        validate(fixture, args.staging_project_ref)
        require(fixture['membership_visible'] is True and sys.stdin.isatty())
        email = getpass.getpass('Synthetic account email: ')
        password = getpass.getpass('Synthetic account password: ')
        verify(fixture, args.staging_project_ref, email, password)
    except (Exception, KeyboardInterrupt):
        print('PILOT_AUTH_SESSION_REJECTED; REVIEW_TEST_SESSION_CLEANUP')
        return 1
    print('PILOT_AUTH_SESSION_MATCH; REVOKED_ACCESS_READS_DENIED; ANDROID_WRITES_AND_DEPLOYMENT_NOT_VERIFIED')
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
