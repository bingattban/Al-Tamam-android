"""Explicit staging Auth identity and read-only RLS fixture acceptance.

Only pre-issued synthetic-account tokens, fixed hosted origin and GET routes.
No login, refresh, logout, DDL, grants, application writes or deployment.
Use an independently reviewed private fixture and a hard external timeout.
"""
import argparse
import getpass
import http.client
import json
from pathlib import Path
import re
import ssl
import sys
from urllib.parse import urlencode

sys.path.insert(0, str(Path(__file__).resolve().parent))

from cloud_pilot_bootstrap import private_bytes
from cloud_pilot_plan import require
from jwks_https import HttpsJwksSource, safe_tls_environment
from jwt_verifier import (MAX_TOKEN, RotatingJwtVerifier, identifier, unique,
                          invalid_constant)

MAX_RESPONSE = 65536
ROLES = ('super_admin', 'admin', 'supervisor')
FIXTURE_KEYS = {'project_ref', 'publishable_key', 'user_id', 'organization_id',
                'role', 'membership_visible', 'allowed_employee_id',
                'denied_employee_id', 'foreign_organization_id', 'foreign_employee_id'}


def validate(fixture, project_ref):
    require(type(project_ref) is str and re.fullmatch(r'[a-z0-9]{20}', project_ref))
    require(type(fixture) is dict and fixture.keys() == FIXTURE_KEYS)
    require(fixture['project_ref'] == project_ref)
    require(type(fixture['publishable_key']) is str and re.fullmatch(
        r'sb_publishable_[A-Za-z0-9_-]{16,256}', fixture['publishable_key']))
    for field in ('user_id', 'organization_id', 'foreign_organization_id',
                  'foreign_employee_id'):
        identifier(fixture[field])
    require(fixture['organization_id'] != fixture['foreign_organization_id'])
    require(type(fixture['role']) is str and fixture['role'] in ROLES)
    visible = fixture['membership_visible']
    require(type(visible) is bool)
    allowed, denied = fixture['allowed_employee_id'], fixture['denied_employee_id']
    if visible:
        identifier(allowed)
    else:
        require(allowed is None)
    if not visible or fixture['role'] == 'supervisor':
        identifier(denied)
        require(denied != allowed)
    else:
        require(denied is None)
    require(fixture['foreign_employee_id'] not in (allowed, denied))


def decode(data):
    return json.loads(data.decode('utf-8'), object_pairs_hook=unique,
                      parse_constant=invalid_constant)


def get_json(host, path, *, key, token):
    require(safe_tls_environment())
    context = ssl.create_default_context(purpose=ssl.Purpose.SERVER_AUTH)
    context.minimum_version = ssl.TLSVersion.TLSv1_2
    require(context.check_hostname and context.verify_mode == ssl.CERT_REQUIRED
            and context.keylog_filename is None and safe_tls_environment())
    connection = http.client.HTTPSConnection(host, port=443, context=context, timeout=8)
    response = None
    try:
        connection.request('GET', path, headers={
            'apikey': key, 'Authorization': 'Bearer ' + token,
            'Accept': 'application/json', 'Accept-Encoding': 'identity',
            'Cache-Control': 'no-cache', 'Connection': 'close',
        })
        response = connection.getresponse()
        require(response.status == 200)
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
            require(0 < expected <= MAX_RESPONSE)
        else:
            require(transfer.lower().strip() == 'chunked' and response.chunked)
        data = response.read(MAX_RESPONSE + 1)
        require(0 < len(data) <= MAX_RESPONSE and
                (expected is None or len(data) == expected))
        return decode(data)
    finally:
        try:
            if response is not None:
                response.close()
        finally:
            connection.close()


def verify(fixture, project_ref, token, *, fetch=get_json,
           verifier_factory=RotatingJwtVerifier, source_factory=HttpsJwksSource):
    validate(fixture, project_ref)
    require(type(token) is str and 0 < len(token) <= MAX_TOKEN and
            re.fullmatch(r'[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+', token))
    host = project_ref + '.supabase.co'
    issuer = 'https://' + host + '/auth/v1'
    verifier = verifier_factory(issuer)
    verifier.refresh(source_factory(issuer))
    claims = verifier(token, issuer)
    user = fixture['user_id']
    require(claims['sub'] == user)
    def read(path):
        # The caller cannot choose an arbitrary route or origin.
        return fetch(host, path, key=fixture['publishable_key'], token=token)
    account = read('/auth/v1/user')
    require(type(account) is dict and account.get('id') == user
            and account.get('is_anonymous', False) is False)
    org = fixture['organization_id']
    foreign_org = fixture['foreign_organization_id']
    def rows(table, columns, **filters):
        return read('/rest/v1/' + table + '?' + urlencode({
            'select': columns, **{k: 'eq.' + v for k, v in filters.items()}, 'limit': '2',
        }))
    def membership(organization):
        return rows('at_memberships', 'organization_id,user_id,role,active',
                    organization_id=organization, user_id=user)
    expected = [{'organization_id': org, 'user_id': user,
                 'role': fixture['role'], 'active': True}] if fixture['membership_visible'] else []
    require(membership(org) == expected)
    require(membership(foreign_org) == [])
    def employee(organization, employee_id):
        return rows('at_employees', 'organization_id,id',
                    organization_id=organization, id=employee_id)
    allowed = fixture['allowed_employee_id']
    if allowed is not None:
        require(employee(org, allowed) == [{'organization_id': org, 'id': allowed}])
    denied = fixture['denied_employee_id']
    if denied is not None:
        require(employee(org, denied) == [])
    require(employee(foreign_org, fixture['foreign_employee_id']) == [])
    # Recheck token expiry and identity after the network observations.
    require(verifier(token, issuer) == claims)


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--staging-project-ref', required=True)
    parser.add_argument('--private-directory', required=True)
    parser.add_argument('--confirm-synthetic-account', required=True, action='store_true')
    args = parser.parse_args(argv)
    try:
        fixture = decode(private_bytes(args.private_directory, 'auth-read-review.json', 16384))
        validate(fixture, args.staging_project_ref)
        require(sys.stdin.isatty())
        token = getpass.getpass('Staging access token: ')
        verify(fixture, args.staging_project_ref, token)
    except (Exception, KeyboardInterrupt):
        print('PILOT_AUTH_READ_REVIEW_REJECTED')
        return 1
    print('PILOT_AUTH_READ_REVIEW_MATCH; LOGIN_REFRESH_LOGOUT_WRITES_AND_DEPLOYMENT_NOT_VERIFIED')
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
