"""Mandatory server crypto suite; independent of Android/stdlib host tests."""
import json
import pathlib
import sys
import time
import unittest
from uuid import UUID

import jwt
from cryptography.hazmat.primitives.asymmetric import ec, rsa
sys.path.insert(0, str(pathlib.Path(__file__).resolve().parents[1] / 'server'))
from jwt_verifier import TrustedJwtVerifier, TokenRejected, RotatingJwtVerifier, MAX_JWKS_BYTES
from verify_fence_gateway import g, request, result, DB
from crypto_jwk_fixtures import p256_jwk
from fence_gateway import GatewayRejected as ServiceGatewayRejected

ISSUER = 'https://example.invalid/auth/v1'


class JwtVerifierTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.ec = ec.generate_private_key(ec.SECP256R1())
        cls.rsa = rsa.generate_private_key(public_exponent=65537, key_size=2048)
        cls.ec_jwk = p256_jwk(cls.ec.public_key(), 'ec')
        cls.rsa_jwk = dict(json.loads(jwt.algorithms.RSAAlgorithm.to_jwk(cls.rsa.public_key())), kid='rsa', alg='RS256')
        cls.verifier = TrustedJwtVerifier(ISSUER, {'keys':[cls.ec_jwk, cls.rsa_jwk]})

    def claims(self, **overrides):
        now = int(time.time())
        r = request()
        return dict(dict(iss=ISSUER, sub=r['actor_user_id'], session_id=r['session_id'], aud='authenticated', role='authenticated', is_anonymous=False, iat=now-10, exp=now+120), **overrides)

    def sign(self, claims=None, key=None, alg='ES256', **header):
        return jwt.encode(self.claims() if claims is None else claims, key or self.ec, algorithm=alg, headers={'kid':'ec', **header})

    def test_full_width_p256_coordinates_and_truncated_rejection(self):
        import base64
        # Known disposable scalars exercise leading zero octets in both axes.
        for scalar, axis in ((379, 'x'), (43, 'y')):
            with self.subTest(axis=axis):
                key = ec.derive_private_key(scalar, ec.SECP256R1())
                jwk = p256_jwk(key.public_key(), 'leading-zero')
                raw = base64.urlsafe_b64decode(jwk[axis] + '=')
                self.assertEqual(len(raw), 32)
                self.assertEqual(raw[0], 0)
                verifier = TrustedJwtVerifier(ISSUER, {'keys':[jwk]})
                claims = self.claims()
                token = self.sign(claims, key, kid='leading-zero')
                self.assertEqual(verifier(token, ISSUER), claims)
                short = base64.urlsafe_b64encode(raw.lstrip(b'\x00')).decode('ascii').rstrip('=')
                with self.assertRaises(TokenRejected):
                    TrustedJwtVerifier(ISSUER, {'keys':[dict(jwk, **{axis:short})]})

    def test_real_es256_and_rs256_and_projection(self):
        for alg,kid,key in [('ES256','ec',self.ec),('RS256','rsa',self.rsa)]:
            c = self.claims(aud=['authenticated'], user_metadata={'role':'super_admin'}, app_metadata={'role':'admin'})
            out = self.verifier(self.sign(c,key,alg,kid=kid),ISSUER)
            self.assertEqual(out,{k:v for k,v in c.items() if not k.endswith('_metadata')})

    def test_tamper_wrong_signer_unknown_kid_and_algorithm(self):
        token=self.sign(); h,p,s=token.split('.')
        for bad in [h+'.'+p+'.'+('A' if s[0]!='A' else 'B')+s[1:], self.sign(key=ec.generate_private_key(ec.SECP256R1())),self.sign(kid='unknown'), self.sign(key=self.rsa,alg='RS256'),jwt.encode(self.claims(),'a'*32,algorithm='HS256',headers={'kid':'ec'}),self.sign(jku='https://example.invalid/keys'), self.sign(crit=['x'])]:
            with self.subTest(kind=bad[:12]), self.assertRaisesRegex(TokenRejected,'^token not authorized$'):
                self.verifier(bad,ISSUER)

    def test_claim_validation_and_expiry(self):
        now=int(time.time())
        variants=[{'exp':now-1},{'iat':now+100},{'nbf':now+100},{'exp':str(now+100)},{'iat':True},{'exp':float(now+100)},{'iss':'https://other.invalid/auth/v1'},{'aud':['authenticated','other']},{'aud':'anon'},{'role':'service_role'},{'is_anonymous':True},{'is_anonymous':'false'},{'sub':str(UUID(int=0))},{'session_id':'bad'}]
        for override in variants:
            with self.subTest(override=override), self.assertRaises(TokenRejected):
                self.verifier(self.sign(self.claims(**override)),ISSUER)
        for field in self.claims():
            c=self.claims();del c[field]
            with self.subTest(missing=field), self.assertRaises(TokenRejected): self.verifier(self.sign(c),ISSUER)
        with self.assertRaises(TokenRejected):self.verifier(self.sign(),'https://other.invalid/auth/v1')

    def test_key_set_validation_and_rotation_snapshot(self):
        for bad in [[],[self.ec_jwk,self.ec_jwk],[dict(self.ec_jwk,d='secret')],[dict(self.ec_jwk,use='enc')],[dict(self.ec_jwk,alg='HS256')],[dict(self.rsa_jwk,key_ops=['sign'])]]:
            with self.assertRaises(TokenRejected): TrustedJwtVerifier(ISSUER,{'keys':bad})
        config={'keys':[dict(self.ec_jwk)]}; v=TrustedJwtVerifier(ISSUER,config);config['keys'].clear()
        self.assertEqual(v(self.sign(),ISSUER)['sub'],self.claims()['sub'])
        rotated=TrustedJwtVerifier(ISSUER,{'keys':[self.rsa_jwk]})
        with self.assertRaises(TokenRejected):rotated(self.sign(),ISSUER)

    def test_malformed_and_duplicate_json(self):
        import base64
        encode=lambda b:base64.urlsafe_b64encode(b).decode().rstrip('=')
        h,p,s=self.sign().split('.')
        # Even a correctly signed duplicate claim must be rejected.
        duplicate=encode(json.dumps(self.claims()).encode()[:-1]+b',"role":"authenticated"}')
        signature=jwt.algorithms.ECAlgorithm(jwt.algorithms.ECAlgorithm.SHA256).sign((h+'.'+duplicate).encode(),self.ec)
        for bad in ['', 'x'*32769, h+'=.'+p+'.'+s, h+'.'+duplicate+'.'+encode(signature), h+'.'+p+'.'+s+'.extra']:
            with self.assertRaises(TokenRejected):self.verifier(bad,ISSUER)

    def test_verified_gateway_and_rejection_before_connection(self):
        r=request(); db=DB(result(r)); body=json.dumps(r).encode()
        self.assertEqual(json.loads(g.settle(body,self.sign(),issuer=ISSUER,verify_jwt=self.verifier,connect=lambda:db))['result'],'fenced')
        for bad in [self.sign(self.claims(session_id=str(UUID(int=9)))),self.sign(self.claims(role='service_role')),self.sign(key=ec.generate_private_key(ec.SECP256R1()))]:
            calls=[]
            with self.assertRaisesRegex(g.GatewayRejected,'^fence outcome unconfirmed$'):
                g.settle(body,bad,issuer=ISSUER,verify_jwt=self.verifier,connect=lambda:calls.append(1))
            self.assertEqual(calls,[])


    def test_rotation_replaces_complete_set_and_unknown_kid_never_fetches(self):
        clock = [10]; calls = []
        v = RotatingJwtVerifier(ISSUER, clock=lambda: clock[0])
        def source(*keys):
            def fetch(url):
                calls.append(url)
                return json.dumps({'keys': keys}).encode()
            return fetch
        with self.assertRaises(TokenRejected): v(self.sign(), ISSUER)
        v.refresh(source(self.ec_jwk))
        self.assertEqual(v(self.sign(), ISSUER)['sub'], self.claims()['sub'])
        with self.assertRaises(TokenRejected): v(self.sign(kid='unknown'), ISSUER)
        self.assertEqual(calls, [ISSUER+'/.well-known/jwks.json'])
        v.refresh(source(self.ec_jwk,self.rsa_jwk))
        new = self.sign(key=self.rsa, alg='RS256', kid='rsa')
        self.assertEqual(v(new,ISSUER)['sub'],self.claims()['sub'])
        v.refresh(source(self.rsa_jwk))
        with self.assertRaises(TokenRejected): v(self.sign(),ISSUER)
        self.assertEqual(v(new,ISSUER)['sub'],self.claims()['sub'])

    def test_snapshot_expiry_and_clock_regression(self):
        clock=[10]; source=lambda _:json.dumps({'keys':[self.ec_jwk]}).encode()
        v=RotatingJwtVerifier(ISSUER,ttl_seconds=5,clock=lambda:clock[0])
        v.refresh(source); clock[0]=14
        v(self.sign(),ISSUER)
        clock[0]=15
        with self.assertRaises(TokenRejected):v(self.sign(),ISSUER)
        v.refresh(source); clock[0]=14
        with self.assertRaises(TokenRejected):v(self.sign(),ISSUER)
        clock[0]=16
        with self.assertRaises(TokenRejected):v(self.sign(),ISSUER)
        v.refresh(source); v(self.sign(),ISSUER)
        def delayed(_):
            clock[0]+=5
            return source(_)
        with self.assertRaises(TokenRejected):v.refresh(delayed)
        with self.assertRaises(TokenRejected):v(self.sign(),ISSUER)

    def test_refresh_failure_never_falls_back_to_old_keys(self):
        v=RotatingJwtVerifier(ISSUER)
        good=lambda _:json.dumps({'keys':[self.ec_jwk]}).encode()
        def failure(_): raise OSError('private network diagnostic')
        for source in [failure,lambda _: b'{}',lambda _: b'{"keys":[],"keys":[]}',lambda _: b'x'*(MAX_JWKS_BYTES+1),lambda _: 'not bytes',lambda _: b'{"keys":[],"extra":1}',lambda _:json.dumps({'keys':[dict(self.ec_jwk,d='secret')]}).encode()]:
            v.refresh(good)
            with self.assertRaisesRegex(TokenRejected,'^token not authorized$'):v.refresh(source)
            with self.assertRaises(TokenRejected):v(self.sign(),ISSUER)

    def test_revocation_cannot_be_undone_by_stale_refresh(self):
        v=RotatingJwtVerifier(ISSUER)
        both=lambda _:json.dumps({'keys':[self.ec_jwk,self.rsa_jwk]}).encode()
        v.refresh(both); v.revoke('ec')
        with self.assertRaises(TokenRejected):v(self.sign(),ISSUER)
        with self.assertRaises(TokenRejected):v.refresh(both)
        v.refresh(lambda _:json.dumps({'keys':[self.rsa_jwk]}).encode())
        v(self.sign(key=self.rsa,alg='RS256',kid='rsa'),ISSUER)
        with self.assertRaises(TokenRejected):v(self.sign(),ISSUER)
        with self.assertRaises(TokenRejected):RotatingJwtVerifier(ISSUER,revoked_kids=('ec',)).refresh(both)

    def test_invalidation_during_refresh_and_single_flight(self):
        import threading
        started=threading.Event(); release=threading.Event(); errors=[]
        v=RotatingJwtVerifier(ISSUER)
        good=lambda _:json.dumps({'keys':[self.ec_jwk]}).encode()
        v.refresh(good)
        def source(url):
            started.set()
            if not release.wait(3):raise RuntimeError('timeout')
            return good(url)
        def worker():
            try:v.refresh(source)
            except Exception as e:errors.append(type(e))
        t=threading.Thread(target=worker);t.start()
        try:
            self.assertTrue(started.wait(3))
            with self.assertRaises(TokenRejected):v(self.sign(),ISSUER)
            with self.assertRaises(TokenRejected):v.refresh(good)
            v.invalidate()
        finally:
            release.set();t.join(3)
        self.assertFalse(t.is_alive()); self.assertEqual(errors,[TokenRejected])
        with self.assertRaises(TokenRejected):v(self.sign(),ISSUER)
        v.refresh(good);v(self.sign(),ISSUER)

    def test_gateway_rejects_expired_snapshot_before_connect(self):
        clock=[0];v=RotatingJwtVerifier(ISSUER,ttl_seconds=1,clock=lambda:clock[0])
        v.refresh(lambda _:json.dumps({'keys':[self.ec_jwk]}).encode())
        clock[0]=1; calls=[]
        with self.assertRaises(g.GatewayRejected):
            g.settle(json.dumps(request()).encode(),self.sign(),issuer=ISSUER,verify_jwt=v,connect=lambda:calls.append(1))
        self.assertEqual(calls,[])


class HttpsJwksTests(unittest.TestCase):
    HOST = 'a' * 20 + '.supabase.co'
    ISSUER = 'https://' + HOST + '/auth/v1'
    URL = ISSUER + '/.well-known/jwks.json'

    @classmethod
    def setUpClass(cls):
        import datetime
        import ssl
        import tempfile
        from cryptography import x509
        from cryptography.hazmat.primitives import hashes, serialization
        from cryptography.x509.oid import NameOID
        cls.tmp = tempfile.TemporaryDirectory()
        cls.addClassCleanup(cls.tmp.cleanup)
        now = datetime.datetime.now(datetime.timezone.utc)
        key = rsa.generate_private_key(public_exponent=65537, key_size=2048)
        subject = x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, cls.HOST)])
        cert = (x509.CertificateBuilder().subject_name(subject).issuer_name(subject)
                .public_key(key.public_key()).serial_number(x509.random_serial_number())
                .not_valid_before(now-datetime.timedelta(days=1))
                .not_valid_after(now+datetime.timedelta(days=1))
                .add_extension(x509.SubjectAlternativeName([x509.DNSName(cls.HOST)]), critical=False)
                .add_extension(x509.BasicConstraints(ca=True, path_length=None), critical=True)
                .sign(key, hashes.SHA256()))
        cert_file = pathlib.Path(cls.tmp.name)/'test-cert.pem'
        key_file = pathlib.Path(cls.tmp.name)/'test-key.pem'
        cert_file.write_bytes(cert.public_bytes(serialization.Encoding.PEM))
        key_file.write_bytes(key.private_bytes(serialization.Encoding.PEM, serialization.PrivateFormat.PKCS8, serialization.NoEncryption()))
        cls.tls_server = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        cls.tls_server.minimum_version = ssl.TLSVersion.TLSv1_2
        cls.tls_server.load_cert_chain(cert_file, key_file)
        cls.cert_file = cert_file
        cls.signing_key = ec.generate_private_key(ec.SECP256R1())
        cls.jwks = json.dumps({'keys': [p256_jwk(cls.signing_key.public_key(), 'test')]}).encode()

    def fetch(self, wire, *, host=None, trust=True, source=None):
        import socket
        import ssl
        import threading
        from unittest.mock import patch
        from jwks_https import HttpsJwksSource
        host = self.HOST if host is None else host
        source = source or HttpsJwksSource('https://' + host + '/auth/v1', timeout_seconds=3)
        with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as listener:
            listener.bind(('127.0.0.1', 0))
            listener.listen(1)
            client = socket.create_connection(listener.getsockname(), timeout=3)
            server, _ = listener.accept()
        server.settimeout(3)
        client.settimeout(3)
        requests = []
        errors = []
        def serve():
            try:
                with self.tls_server.wrap_socket(server, server_side=True) as tls:
                    data = bytearray()
                    while b'\r\n\r\n' not in data:
                        chunk = tls.recv(4096)
                        if not chunk or len(data) > 16384:
                            raise OSError('request incomplete')
                        data.extend(chunk)
                    requests.append(bytes(data))
                    tls.sendall(wire)
            except (OSError, ssl.SSLError) as exc:
                errors.append(type(exc))
            finally:
                server.close()
        worker = threading.Thread(target=serve, daemon=True)
        worker.start()
        ctx = ssl.create_default_context(cafile=str(self.cert_file)) if trust else ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
        try:
            with patch.dict('os.environ', {}, clear=True), patch('socket.create_connection', return_value=client) as dial, patch('ssl.create_default_context', return_value=ctx):
                value = source('https://' + host + '/auth/v1/.well-known/jwks.json')
                self.assertEqual(dial.call_count, 1)
                self.assertEqual(dial.call_args.args[0], (host, 443))
            self.assertEqual(len(requests), 1)
            self.assertTrue(requests[0].startswith(b'GET /auth/v1/.well-known/jwks.json HTTP/1.1\r\n'))
            for forbidden in (b'authorization:', b'apikey:', b'cookie:'):
                self.assertNotIn(forbidden, requests[0].lower())
            return value
        finally:
            client.close()
            worker.join(4)
            self.assertFalse(worker.is_alive())

    def response(self, body=None, *, status=b'200 OK', headers=None):
        body = self.jwks if body is None else body
        if headers is None:
            headers = b'Content-Type: application/json\r\nContent-Length: '+str(len(body)).encode()+b'\r\n'
        return b'HTTP/1.1 '+status+b'\r\nConnection: close\r\n'+headers+b'\r\n'+body

    def test_real_tls_discovery_and_rotation_integration(self):
        self.assertEqual(self.fetch(self.response()), self.jwks)
        v = RotatingJwtVerifier(self.ISSUER)
        v.refresh(lambda _: self.fetch(self.response()))
        now = int(time.time())
        r = request()
        token = jwt.encode(dict(iss=self.ISSUER, sub=r['actor_user_id'], session_id=r['session_id'], aud='authenticated', role='authenticated', is_anonymous=False, iat=now-1, exp=now+60), self.signing_key, algorithm='ES256', headers={'kid':'test'})
        self.assertEqual(v(token, self.ISSUER)['sub'], r['actor_user_id'])
        with self.assertRaises(TokenRejected):
            v.refresh(lambda _: self.fetch(self.response(status=b'503 Unavailable')))
        with self.assertRaises(TokenRejected):
            v(token, self.ISSUER)

    def test_real_tls_wrong_hostname_and_untrusted_certificate(self):
        with self.assertRaisesRegex(TokenRejected, '^token not authorized$'):
            self.fetch(self.response(), host='b'*20+'.supabase.co')
        with self.assertRaises(TokenRejected): self.fetch(self.response(), trust=False)

    def test_fixed_host_and_exact_path_before_any_connection(self):
        from jwks_https import HttpsJwksSource
        from unittest.mock import patch
        with patch('http.client.HTTPSConnection') as dial:
            for bad in ('http://'+self.HOST+'/auth/v1', self.ISSUER+'/', 'https://user@'+self.HOST+'/auth/v1', 'https://'+self.HOST+':443/auth/v1', 'https://'+self.HOST+'.evil.invalid/auth/v1', 'https://127.0.0.1/auth/v1'):
                with self.subTest(bad=bad), self.assertRaises(TokenRejected): HttpsJwksSource(bad)
            source = HttpsJwksSource(self.ISSUER)
            for bad in (self.URL+'?x=1', self.URL+'#x', self.URL.replace(self.HOST, 'b'*20+'.supabase.co'), self.ISSUER):
                with self.assertRaises(TokenRejected): source(bad)
            for bad in (0, 16, True, 1.2):
                with self.assertRaises(TokenRejected): HttpsJwksSource(self.ISSUER, timeout_seconds=bad)
            dial.assert_not_called()

    def test_http_status_redirect_and_ambiguous_or_invalid_headers(self):
        n = str(len(self.jwks)).encode()
        for headers, status in [
            (b'Location: https://evil.invalid/keys\r\nContent-Length: 0\r\n', b'302 Found'),
            (b'Content-Type: text/html\r\nContent-Length: '+n+b'\r\n', b'200 OK'),
            (b'Content-Type: application/json\r\nContent-Length: '+n+b'\r\nContent-Length: '+n+b'\r\n', b'200 OK'),
            (b'Content-Type: application/json\r\nContent-Encoding: gzip\r\nContent-Length: '+n+b'\r\n', b'200 OK'),
            (b'Content-Type: application/json\r\nTransfer-Encoding: chunked\r\nContent-Length: '+n+b'\r\n', b'200 OK'),
            (b'Content-Type: application/json\r\n', b'200 OK'),
            (b'Content-Type: application/json\r\nContent-Length: 999999\r\n', b'200 OK'),
            (b'Content-Type: application/json\r\nContent-Length: '+str(len(self.jwks)+1).encode()+b'\r\n', b'200 OK'),
        ]:
            with self.subTest(headers=headers,status=status), self.assertRaises(TokenRejected):
                self.fetch(self.response(status=status,headers=headers))

    def test_chunked_framing_and_size_limit(self):
        headers=b'Content-Type: application/jwk-set+json; charset=utf-8\r\nTransfer-Encoding: chunked\r\n'
        chunk=lambda b: format(len(b),'x').encode()+b'\r\n'+b+b'\r\n'
        self.assertEqual(self.fetch(self.response(chunk(self.jwks)+b'0\r\n\r\n',headers=headers)),self.jwks)
        for bad in (chunk(self.jwks),chunk(b'x'*(MAX_JWKS_BYTES+1))+b'0\r\n\r\n'):
            with self.assertRaises(TokenRejected):self.fetch(self.response(bad,headers=headers))

    def test_late_response_rejected_and_connection_failure_opaque(self):
        from jwks_https import HttpsJwksSource
        from unittest.mock import patch
        source=HttpsJwksSource(self.ISSUER, timeout_seconds=1)
        with patch.dict('os.environ',{},clear=True), patch('jwks_https.time.monotonic',side_effect=[0,2]), patch('http.client.HTTPSConnection') as dial:
            with self.assertRaisesRegex(TokenRejected,'^token not authorized$'):source(self.URL)
            dial.assert_not_called()
        with patch.dict('os.environ',{},clear=True), patch('http.client.HTTPSConnection',side_effect=OSError('private infrastructure details')):
            with self.assertRaisesRegex(TokenRejected,'^token not authorized$'):source(self.URL)


    def test_environment_cannot_override_trust_or_log_tls_keys(self):
        from jwks_https import HttpsJwksSource, TLS_ENVIRONMENT
        from unittest.mock import patch
        source=HttpsJwksSource(self.ISSUER)
        for name in sorted(TLS_ENVIRONMENT):
            for value in ('', 'unexpected'):
                with self.subTest(name=name,value=value), patch.dict('os.environ',{name:value},clear=True), patch('ssl.create_default_context') as context, patch('http.client.HTTPSConnection') as dial:
                    with self.assertRaisesRegex(TokenRejected,'^token not authorized$'):
                        source(self.URL)
                    context.assert_not_called(); dial.assert_not_called()

    def test_preconfigured_keylogging_context_is_rejected(self):
        import ssl
        from jwks_https import HttpsJwksSource
        from unittest.mock import patch
        ctx=ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
        ctx.keylog_filename=str(pathlib.Path(self.tmp.name)/'synthetic-keylog.txt')
        with patch.dict('os.environ',{},clear=True), patch('ssl.create_default_context',return_value=ctx), patch('http.client.HTTPSConnection') as dial:
            with self.assertRaises(TokenRejected): HttpsJwksSource(self.ISSUER)(self.URL)
            dial.assert_not_called()


class FenceServiceTests(unittest.TestCase):
    ISSUER = 'https://' + 'a'*20 + '.supabase.co/auth/v1'

    def setUp(self):
        import tempfile
        from revocation_journal import RevocationJournal
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.path = pathlib.Path(self.temp.name) / 'revoked.txt'
        RevocationJournal.initialize(self.path, self.ISSUER)
        self.key = ec.generate_private_key(ec.SECP256R1())
        self.jwks = json.dumps({'keys':[p256_jwk(self.key.public_key(), 'service')]}).encode()
        self.req = request()
        self.db = DB(result(self.req))
        self.connections = []
        self.body = json.dumps(self.req).encode()

    def service(self, **kwargs):
        from fence_service import FenceService
        service = FenceService(self.ISSUER, connect=self.connect, revocation_path=self.path, **kwargs)
        self.addCleanup(service.close)
        return service

    def token(self, **extra):
        now = int(time.time())
        claims = dict(iss=self.ISSUER, sub=self.req['actor_user_id'], session_id=self.req['session_id'], aud='authenticated', role='authenticated', is_anonymous=False, iat=now-1, exp=now+60)
        return jwt.encode(dict(claims, **extra), self.key, algorithm='ES256', headers={'kid':'service'})

    def connect(self):
        self.connections.append(True)
        return self.db

    def test_explicit_refresh_and_bound_dependencies(self):
        from fence_service import FenceService
        from unittest.mock import patch
        with patch('jwks_https.HttpsJwksSource.__call__', return_value=self.jwks) as fetch:
            service = self.service()
            fetch.assert_not_called()
            with self.assertRaises(ServiceGatewayRejected): service.settle(self.body,self.token())
            self.assertFalse(self.connections)
            service.refresh_keys()
            fetch.assert_called_once_with(self.ISSUER+'/.well-known/jwks.json')
            reply = service.settle(self.body,self.token(user_metadata={'role':'super_admin'}))
            self.assertEqual(json.loads(reply)['result'],'fenced')
            self.assertEqual(self.db.events[-2:], ['commit','close'])
            claims = json.loads(next(e[1][1] for e in self.db.events if isinstance(e,tuple) and e[0] == g.NORMAL_SQL))
            self.assertNotIn('user_metadata',claims)
            self.assertEqual(claims['role'],'authenticated')
            fetch.assert_called_once()

    def test_restricted_service_uses_only_wrapper_and_never_falls_back(self):
        from unittest.mock import patch
        with patch('jwks_https.HttpsJwksSource.__call__', return_value=self.jwks):
            service = self.service(restricted_execution=True)
            service.refresh_keys()
            self.assertEqual(json.loads(service.settle(self.body,self.token()))['result'],'fenced')
            calls = [event[0] for event in self.db.events if isinstance(event,tuple)]
            self.assertIn(g.RESTRICTED_NORMAL_SQL,calls)
            self.assertNotIn(g.NORMAL_SQL,calls)
            self.db = DB(result(self.req),fail=g.RESTRICTED_NORMAL_SQL)
            with self.assertRaises(ServiceGatewayRejected):
                service.settle(self.body,self.token())
            calls = [event[0] for event in self.db.events if isinstance(event,tuple)]
            self.assertIn(g.RESTRICTED_NORMAL_SQL,calls)
            self.assertNotIn(g.NORMAL_SQL,calls)
            self.assertIn('rollback',self.db.events)
            self.assertNotIn('commit',self.db.events)

    def test_restricted_service_mode_is_only_trusted_startup_boolean(self):
        from fence_service import FenceService
        for mode in ('true',1,None):
            with self.subTest(mode=mode), self.assertRaises(TokenRejected):
                FenceService(self.ISSUER,connect=self.connect,revocation_path=self.path,
                             restricted_execution=mode)
        service = self.service(restricted_execution=True)
        with self.assertRaises(TypeError):
            service.settle(self.body,self.token(),restricted_execution=False)
        self.assertFalse(self.connections)

    def test_revoke_invalidate_and_failed_refresh_deny_before_database(self):
        from fence_service import FenceService
        from unittest.mock import patch
        with patch('jwks_https.HttpsJwksSource.__call__', return_value=self.jwks) as fetch:
            service = self.service()
            service.refresh_keys()
            with self.assertRaises(ServiceGatewayRejected): service.settle(self.body,self.token(session_id=str(UUID(int=99))))
            service.invalidate_keys()
            with self.assertRaises(ServiceGatewayRejected): service.settle(self.body,self.token())
            service.refresh_keys()
            fetch.side_effect = OSError('private details')
            with self.assertRaises(TokenRejected): service.refresh_keys()
            with self.assertRaises(ServiceGatewayRejected): service.settle(self.body,self.token())
            fetch.side_effect = None
            service.refresh_keys()
            service.revoke_key('service')
            with self.assertRaises(TokenRejected): service.refresh_keys()
            with self.assertRaises(ServiceGatewayRejected): service.settle(self.body,self.token())
            self.assertFalse(self.connections)

    def test_no_client_override_or_untrusted_startup(self):
        from fence_service import FenceService
        from unittest.mock import patch
        with patch('jwks_https.HttpsJwksSource.__call__', return_value=self.jwks) as fetch:
            with self.assertRaises(TokenRejected): FenceService('https://evil.invalid/auth/v1',connect=self.connect,revocation_path=self.path)
            with self.assertRaises(TokenRejected): FenceService(self.ISSUER,connect=None,revocation_path=self.path)
            service = self.service()
            service.revoke_key('service')
            with self.assertRaises(TokenRejected): service.refresh_keys()
            with self.assertRaises(TypeError): service.settle(self.body,self.token(),issuer='https://evil.invalid/auth/v1')
            self.assertFalse(self.connections)

    def test_durable_revocation_survives_restart(self):
        from unittest.mock import patch
        with patch('jwks_https.HttpsJwksSource.__call__', return_value=self.jwks):
            service = self.service()
            service.refresh_keys()
            service.revoke_key('service')
            service.revoke_key('service')
            self.assertEqual(self.path.read_text().splitlines().count('service'), 1)
            service.close()
            restarted = self.service()
            with self.assertRaises(TokenRejected): restarted.refresh_keys()
            with self.assertRaises(ServiceGatewayRejected): restarted.settle(self.body,self.token())
            self.assertFalse(self.connections)

    def test_missing_corrupt_wrong_issuer_and_permissions(self):
        from revocation_journal import RevocationJournal
        with self.assertRaises(TokenRejected): RevocationJournal(self.path, ISSUER)
        original = self.path.read_bytes()
        for invalid in (original + b'partial', original + b'x\nx\n', original + b'x\r\n'):
            self.path.write_bytes(invalid)
            with self.assertRaises(TokenRejected): self.service()
        self.path.write_bytes(original)
        self.path.chmod(0o644)
        with self.assertRaises(TokenRejected): self.service()
        self.path.unlink()
        with self.assertRaises(TokenRejected): self.service()
        self.assertFalse(self.path.exists())
        self.assertFalse(self.connections)

    def test_exclusive_lease_and_no_overwrite(self):
        from revocation_journal import RevocationJournal
        service = self.service()
        with self.assertRaises(TokenRejected): self.service()
        original = self.path.read_bytes()
        with self.assertRaises(TokenRejected): RevocationJournal.initialize(self.path, self.ISSUER, ('service',))
        self.assertEqual(self.path.read_bytes(), original)
        service.close()
        self.service()

    def test_failed_persistence_latches_denial(self):
        from unittest.mock import patch
        with patch('jwks_https.HttpsJwksSource.__call__', return_value=self.jwks):
            service = self.service()
            service.refresh_keys()
            with patch('revocation_journal.os.fsync', side_effect=OSError('private disk error')):
                with self.assertRaises(TokenRejected): service.revoke_key('service')
            with self.assertRaises(TokenRejected): service.refresh_keys()
            with self.assertRaises(ServiceGatewayRejected): service.settle(self.body,self.token())
            self.assertFalse(self.connections)
            service.close()
            # A complete append was written before fsync failed. Startup verifies
            # and flushes it, never dropping a visible tombstone.
            restarted = self.service()
            with self.assertRaises(TokenRejected): restarted.refresh_keys()

    def test_admission_limit_rejects_before_verification_and_recovers(self):
        import threading
        from concurrent.futures import ThreadPoolExecutor
        from unittest.mock import patch
        entered = threading.Barrier(3)
        release = threading.Event()
        guard = threading.Lock()
        opened = []
        req = self.req

        class BlockingDB(DB):
            def commit(self):
                entered.wait(timeout=5)
                if not release.wait(timeout=5):
                    raise RuntimeError('test gate timed out')
                super().commit()

        def connect():
            with guard:
                db = BlockingDB(result(req)) if len(opened) < 2 else DB(result(req))
                opened.append(db)
                return db

        self.connect = connect
        with patch('jwks_https.HttpsJwksSource.__call__', return_value=self.jwks):
            service = self.service(max_inflight=2)
            service.refresh_keys()
            token = self.token()
            with ThreadPoolExecutor(max_workers=8) as executor:
                running = [executor.submit(service.settle, self.body, token) for _ in range(2)]
                try:
                    entered.wait(timeout=5)
                    # Even a malformed request cannot reach the gateway when full.
                    with patch('fence_service.settle', side_effect=AssertionError('unexpected admission')) as call:
                        rejected = [executor.submit(service.settle, b'invalid', 'bad') for _ in range(6)]
                        for future in rejected:
                            with self.assertRaisesRegex(ServiceGatewayRejected, '^fence outcome unconfirmed$'):
                                future.result(timeout=2)
                        call.assert_not_called()
                    self.assertEqual(len(opened), 2)
                finally:
                    release.set()
                for future in running:
                    self.assertEqual(json.loads(future.result(timeout=5))['result'], 'fenced')
            self.assertEqual(json.loads(service.settle(self.body, token))['result'], 'fenced')
            self.assertEqual(len(opened), 3)
            self.assertTrue(all(db.events[-2:] == ['commit', 'close'] for db in opened))

    def test_admission_slots_released_after_invalid_token_and_commit_failure(self):
        from unittest.mock import patch
        with patch('jwks_https.HttpsJwksSource.__call__', return_value=self.jwks):
            service = self.service(max_inflight=1)
            service.refresh_keys()
            with self.assertRaises(ServiceGatewayRejected):
                service.settle(self.body, 'invalid')
            self.assertEqual(self.connections, [])
            self.db.fail = 'commit'
            with self.assertRaises(ServiceGatewayRejected):
                service.settle(self.body, self.token())
            self.assertEqual(self.db.events[-2:], ['rollback', 'close'])
            self.db = DB(result(self.req))
            self.assertEqual(json.loads(service.settle(self.body, self.token()))['result'], 'fenced')
            self.assertEqual(len(self.connections), 2)

    def test_admission_settings_are_bounded_and_checked_before_journal(self):
        from unittest.mock import patch
        for value in (0, -1, 17, True, 1.0, '4', None):
            with self.subTest(value=value), patch('fence_service.RevocationJournal') as journal:
                with self.assertRaises(TokenRejected): self.service(max_inflight=value)
                journal.assert_not_called()
        for value in (1, 16):
            service = self.service(max_inflight=value)
            service.close()

    def test_seed_and_symlink_rejected(self):
        from revocation_journal import RevocationJournal
        other = self.path.with_name('seeded.txt')
        RevocationJournal.initialize(other, self.ISSUER, ('service',))
        store = RevocationJournal(other, self.ISSUER)
        self.assertEqual(store.revoked, ('service',))
        store.close()
        link = self.path.with_name('link.txt')
        link.symlink_to(other)
        with self.assertRaises(TokenRejected): RevocationJournal(link,self.ISSUER)

class CloudPilotPlanTests(unittest.TestCase):
    REF = 'a' * 20

    def setUp(self):
        import datetime
        import hashlib
        import tempfile
        from cryptography import x509
        from cryptography.hazmat.primitives import hashes, serialization
        from cryptography.x509.oid import NameOID
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.directory = pathlib.Path(self.tmp.name).resolve()
        self.ca = self.directory / 'postgres-root.crt'
        key = ec.generate_private_key(ec.SECP256R1())
        now = datetime.datetime.now(datetime.timezone.utc)
        name = x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, 'Synthetic pilot CA')])
        self.cert = (x509.CertificateBuilder().subject_name(name).issuer_name(name)
                     .public_key(key.public_key()).serial_number(x509.random_serial_number())
                     .not_valid_before(now-datetime.timedelta(days=1))
                     .not_valid_after(now+datetime.timedelta(days=1))
                     .add_extension(x509.BasicConstraints(ca=True, path_length=None), critical=True)
                     .sign(key, hashes.SHA256()).public_bytes(serialization.Encoding.PEM))
        self.ca.write_bytes(self.cert)
        self.ca.chmod(0o600)
        self.digest = hashlib.sha256(self.cert).hexdigest()

    def plan(self, **extra):
        from cloud_pilot_plan import prepare_pilot
        from unittest.mock import patch
        with patch.dict('os.environ', {}, clear=True):
            return prepare_pilot(**dict(dict(trusted_project_ref=self.REF,
                state_directory=str(self.directory), ca_sha256=self.digest), **extra))

    def test_exact_origin_and_tls_no_network_or_credential(self):
        from unittest.mock import patch
        with patch('socket.create_connection', side_effect=AssertionError('network forbidden')) as network:
            p = self.plan()
        network.assert_not_called()
        self.assertEqual(p['issuer'], 'https://' + self.REF + '.supabase.co/auth/v1')
        self.assertEqual(dict(p['database_options']), dict(host='db.'+self.REF+'.supabase.co',
            port=5432, dbname='postgres', user='altamam_fence_gateway', sslmode='verify-full',
            sslrootcert=str(self.ca), ssl_min_protocol_version='TLSv1.2', gssencmode='disable',
            connect_timeout=8, application_name='altamam-fence-pilot'))
        self.assertFalse(p['network_enabled'])
        self.assertEqual(p['revocation_path'], str(self.directory/'revoked.txt'))
        self.assertFalse((self.directory/'revoked.txt').exists())
        with self.assertRaises(TypeError): p['network_enabled'] = True
        with self.assertRaises(TypeError): p['database_options']['sslmode'] = 'disable'

    def test_reject_host_injection_and_caller_overrides(self):
        from cloud_pilot_plan import PilotConfigRejected
        for bad in (self.REF.upper(), self.REF+'@evil.invalid', 'https://'+self.REF,
                    self.REF+',evil.invalid', self.REF+'\n', '', None):
            with self.subTest(bad=bad), self.assertRaisesRegex(PilotConfigRejected, '^cloud pilot configuration rejected$'):
                self.plan(trusted_project_ref=bad)
        for extra in ({'user':'postgres'}, {'sslmode':'disable'}, {'host':'evil.invalid'},
                      {'password':'secret'}, {'network_enabled':True}):
            with self.assertRaises(TypeError): self.plan(**extra)

    def test_digest_wrong_ca_and_noncertificate(self):
        import hashlib
        from cloud_pilot_plan import PilotConfigRejected
        for bad in ('0'*64, self.digest.upper(), 'bad'):
            with self.assertRaises(PilotConfigRejected): self.plan(ca_sha256=bad)
        self.ca.write_bytes(b'not a certificate')
        with self.assertRaises(PilotConfigRejected): self.plan(ca_sha256=hashlib.sha256(self.ca.read_bytes()).hexdigest())
        self.ca.write_bytes(self.cert+b'-----BEGIN PRIVATE KEY-----\nsecret\n')
        with self.assertRaises(PilotConfigRejected): self.plan(ca_sha256=hashlib.sha256(self.ca.read_bytes()).hexdigest())

    def test_private_external_files_and_links(self):
        from cloud_pilot_plan import PilotConfigRejected, SOURCE_ROOT
        for mode in (0o644,0o666):
            self.ca.chmod(mode)
            with self.assertRaises(PilotConfigRejected): self.plan()
        self.ca.chmod(0o600)
        self.directory.chmod(0o755)
        with self.assertRaises(PilotConfigRejected): self.plan()
        self.directory.chmod(0o700)
        for path in ('relative', str(SOURCE_ROOT), str(self.directory/'missing')):
            with self.assertRaises(PilotConfigRejected): self.plan(state_directory=path)
        other=self.directory/'other.crt'
        self.ca.rename(other)
        self.ca.symlink_to(other)
        with self.assertRaises(PilotConfigRejected): self.plan()
        self.ca.unlink()
        import os
        os.link(other,self.ca)
        with self.assertRaises(PilotConfigRejected): self.plan()
        self.ca.unlink()
        os.mkfifo(self.ca,0o600)
        with self.assertRaises(PilotConfigRejected): self.plan()

    def test_reject_inherited_libpq_and_tls_settings(self):
        from cloud_pilot_plan import prepare_pilot, PilotConfigRejected
        from unittest.mock import patch
        for name in ('PGHOSTADDR','PGSERVICE','PGPASSWORD','PGOPTIONS','PGSSLMODE',
                     'PGSSLROOTCERT','SSL_CERT_FILE','SSL_CERT_DIR','SSLKEYLOGFILE','OPENSSL_CONF',
                     'OPENSSL_MODULES','OPENSSL_CONF_INCLUDE'):
            with patch.dict('os.environ',{name:'unexpected'},clear=True), self.assertRaises(PilotConfigRejected):
                prepare_pilot(trusted_project_ref=self.REF,state_directory=str(self.directory),ca_sha256=self.digest)


    def test_role_screen_rejects_each_unsafe_attribute_and_duplicate(self):
        from cloud_pilot_plan import screen_pilot_role, ROLE_SCREEN_SQL, ROLE, PilotConfigRejected
        from unittest.mock import MagicMock
        good=(ROLE, True, True, True, True, True, True)
        cursor=MagicMock(); cursor.fetchone.side_effect=[good,None]
        screen_pilot_role(cursor)
        cursor.execute.assert_called_once_with(ROLE_SCREEN_SQL,(ROLE,))
        for row in [None, ('postgres',*good[1:]), list(good), good[:-1],
                    *(good[:i]+(bad,)+good[i+1:] for i in range(1,7) for bad in (False,None,1))]:
            cursor=MagicMock(); cursor.fetchone.side_effect=[row,None]
            with self.assertRaisesRegex(PilotConfigRejected,'^cloud pilot configuration rejected$'):
                screen_pilot_role(cursor)
        cursor=MagicMock(); cursor.fetchone.side_effect=[good,good]
        with self.assertRaises(PilotConfigRejected): screen_pilot_role(cursor)
        cursor=MagicMock(); cursor.execute.side_effect=OSError('private DB details')
        with self.assertRaisesRegex(PilotConfigRejected,'^cloud pilot configuration rejected$'):
            screen_pilot_role(cursor)


if __name__ == '__main__':unittest.main(verbosity=2)
