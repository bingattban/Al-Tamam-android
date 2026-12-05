"""Owner-operated, synthetic staging Auth creation only. Never run in Android or CI.

This is an alternative to the official dashboard, not an application endpoint.
Use a trusted local administrative terminal. No SQL Auth writes, no passwords
or keys in arguments, environment, files, output, or repository. No updates,
deletes, retries, membership grants, or production target selection.
"""
import argparse
import getpass
import http.client
import json
import os
import re
import ssl
import sys
import uuid
import warnings

PROJECT_REF = 'mdsgceocupnlqawyfael'
HOST = PROJECT_REF + '.supabase.co'
NAMES = ('pilotroot', 'pilotadmin', 'pilotsupervisor')
EMAILS = tuple(name + '@bingattban.com' for name in NAMES)
LIST = '/auth/v1/admin/users?page=1&per_page=4'
CREATE = '/auth/v1/admin/users'
MAX_RESPONSE = 256 * 1024
TLS_ENV = {'SSL_CERT_FILE', 'SSL_CERT_DIR', 'SSLKEYLOGFILE',
           'OPENSSL_CONF', 'OPENSSL_MODULES', 'OPENSSL_CONF_INCLUDE'}


class ProvisionRejected(Exception):
    pass


def require(condition):
    if not condition:
        raise ProvisionRejected('Synthetic Auth provisioning rejected')


def unique(pairs):
    result = {}
    for name, value in pairs:
        require(name not in result)
        result[name] = value
    return result


def invalid_constant(_):
    raise ProvisionRejected('Invalid JSON constant')


def valid_key(key):
    return type(key) is str and re.fullmatch(r'sb_secret_[A-Za-z0-9_-]{16,256}', key) is not None


def valid_password(password):
    return (type(password) is str and 16 <= len(password) <= 72
            and password.isascii() and all(33 <= ord(c) <= 126 for c in password)
            and any(c.islower() for c in password) and any(c.isupper() for c in password)
            and any(c.isdigit() for c in password) and any(not c.isalnum() for c in password))


def safe_tls_environment():
    return not any(name.upper() in TLS_ENV for name in os.environ)


def request(method, path, *, key, fields=None):
    require(valid_key(key) and safe_tls_environment())
    require((method, path) in (('GET', LIST), ('POST', CREATE)))
    if method == 'GET':
        require(fields is None)
        body = None
    else:
        require(type(fields) is dict and fields.keys() == {'email', 'password', 'email_confirm'}
                and fields['email'] in EMAILS and valid_password(fields['password'])
                and fields['email_confirm'] is True)
        body = json.dumps(fields, separators=(',', ':')).encode('ascii')
    context = ssl.create_default_context(purpose=ssl.Purpose.SERVER_AUTH)
    context.minimum_version = ssl.TLSVersion.TLSv1_2
    require(context.check_hostname and context.verify_mode == ssl.CERT_REQUIRED
            and context.keylog_filename is None and safe_tls_environment())
    headers = {'apikey': key, 'Accept': 'application/json', 'Accept-Encoding': 'identity',
               'Cache-Control': 'no-store', 'Connection': 'close',
               'User-Agent': 'AlTamam-staging-owner/1'}
    if body is not None:
        headers['Content-Type'] = 'application/json'
    conn = http.client.HTTPSConnection(HOST, port=443, context=context, timeout=10)
    response = None
    try:
        # http.client does not follow redirects, consult environment proxies or retry.
        conn.request(method, path, body=body, headers=headers)
        response = conn.getresponse()
        require(response.status in ((200,) if method == 'GET' else (200, 201)))
        def single(name):
            values = response.headers.get_all(name, [])
            require(len(values) <= 1)
            return values[0] if values else None
        mime = single('Content-Type')
        require(mime is not None and re.fullmatch(
            r'application/json(?:\s*;\s*charset\s*=\s*(?:utf-8|"utf-8"))?\s*',
            mime, re.IGNORECASE))
        encoding = single('Content-Encoding')
        require(encoding is None or encoding.strip().lower() == 'identity')
        length, transfer = single('Content-Length'), single('Transfer-Encoding')
        require((length is None) != (transfer is None))
        if length is not None:
            require(re.fullmatch(r'[0-9]{1,6}', length) and 0 < int(length) <= MAX_RESPONSE)
        else:
            require(transfer.strip().lower() == 'chunked' and response.chunked)
        raw = response.read(MAX_RESPONSE + 1)
        require(0 < len(raw) <= MAX_RESPONSE and (length is None or len(raw) == int(length)))
        value = json.loads(raw.decode('utf-8'), object_pairs_hook=unique,
                           parse_constant=invalid_constant)
        require(type(value) is dict)
        return value
    finally:
        try:
            if response is not None:
                response.close()
        finally:
            conn.close()


def account(row, expected_email=None):
    require(type(row) is dict)
    email, user_id = row.get('email'), row.get('id')
    require(type(email) is str and email in EMAILS and (expected_email is None or email == expected_email))
    require(type(user_id) is str and re.fullmatch(r'[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}', user_id)
            and uuid.UUID(user_id).int != 0)
    require(row.get('aud') == 'authenticated' and row.get('role') == 'authenticated'
            and row.get('is_anonymous') is False
            and type(row.get('email_confirmed_at')) is str and bool(row['email_confirmed_at'])
            and row.get('deleted_at') is None and row.get('banned_until') is None)
    return email, user_id


def inventory(value):
    require(type(value) is dict and type(value.get('users')) is list and len(value['users']) <= 3)
    result = {}
    for row in value['users']:
        email, user_id = account(row)
        require(email not in result and user_id not in result.values())
        result[email] = user_id
    return result


def provision(key, password_for, *, send=request):
    require(valid_key(key))
    existing = inventory(send('GET', LIST, key=key))
    missing = [email for email in EMAILS if email not in existing]
    # Collect and validate all missing passwords before any create request.
    passwords = {email: password_for(email) for email in missing}
    require(all(valid_password(p) for p in passwords.values())
            and len(set(passwords.values())) == len(passwords))
    expected = dict(existing)
    try:
        for email in missing:
            row = send('POST', CREATE, key=key, fields={
                'email': email, 'password': passwords.pop(email), 'email_confirm': True})
            _, user_id = account(row, email)
            require(user_id not in expected.values())
            expected[email] = user_id
        require(inventory(send('GET', LIST, key=key)) == expected and set(expected) == set(EMAILS))
        return len(missing)
    finally:
        passwords.clear()


def hidden(prompt):
    require(sys.stdin.isatty() and sys.stderr.isatty())
    with warnings.catch_warnings():
        warnings.simplefilter('error', getpass.GetPassWarning)
        return getpass.getpass(prompt)


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--staging-project-ref', required=True, choices=[PROJECT_REF])
    parser.add_argument('--confirm-synthetic-auth-create', required=True, action='store_true')
    args = parser.parse_args(argv)
    try:
        require(args.staging_project_ref == PROJECT_REF and args.confirm_synthetic_auth_create)
        key = hidden('Staging secret API key (hidden): ')
        def password_for(email):
            first = hidden('New strong password for ' + email + ': ')
            require(first == hidden('Confirm password: '))
            return first
        count = provision(key, password_for)
    except (Exception, KeyboardInterrupt):
        print('PILOT_AUTH_CREATE_REJECTED; inspect Auth dashboard for partial creation before rerunning.')
        return 1
    print(f'PILOT_AUTH_INVENTORY_MATCH; created={count}; MEMBERSHIP_BINDING_AND_LIVE_LOGIN_NOT_VERIFIED')
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
