"""Deterministic synthetic certificate tests; no network or private credentials."""
from datetime import datetime, timedelta, timezone
import importlib.util
from pathlib import Path
import sys
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / 'server'))


@unittest.skipUnless(importlib.util.find_spec('cryptography'), 'cryptography required by PostgreSQL acceptance')
class CertificateTests(unittest.TestCase):
    def setUp(self):
        from cryptography import x509
        from cryptography.hazmat.primitives.asymmetric import ec
        from pilot_certificate import verify_certificate_identity
        self.x509 = x509
        self.key = ec.generate_private_key(ec.SECP256R1())
        self.now = datetime(2026, 1, 1, tzinfo=timezone.utc)
        self.verify = verify_certificate_identity

    def cert(self, *, names=('pilot.example',), start=-1, end=1, ca=False, eku=None):
        from cryptography.hazmat.primitives import hashes, serialization
        from cryptography.x509.oid import NameOID
        x = self.x509
        name = x.Name([x.NameAttribute(NameOID.COMMON_NAME, 'pilot.example')])
        builder = (x.CertificateBuilder().subject_name(name).issuer_name(name)
                   .public_key(self.key.public_key()).serial_number(x.random_serial_number())
                   .not_valid_before(self.now + timedelta(days=start))
                   .not_valid_after(self.now + timedelta(days=end))
                   .add_extension(x.BasicConstraints(ca=ca, path_length=None), critical=True))
        if names is not None:
            builder = builder.add_extension(x.SubjectAlternativeName([x.DNSName(n) for n in names]), critical=False)
        if eku is not None:
            builder = builder.add_extension(x.ExtendedKeyUsage(eku), critical=False)
        return builder.sign(self.key, hashes.SHA256()).public_bytes(serialization.Encoding.PEM)

    def test_exact_dns_san_and_valid_chain_dates(self):
        self.verify(self.cert() + self.cert(ca=True), 'PILOT.EXAMPLE', now=self.now)

    def test_no_cn_fallback_wildcard_or_other_host(self):
        for names in (None, ('*.example',), ('other.example',)):
            with self.subTest(names=names), self.assertRaises(Exception):
                self.verify(self.cert(names=names), 'pilot.example', now=self.now)
        with self.assertRaises(ValueError):
            self.verify(self.cert(names=('127.0.0.1',)), '127.0.0.1', now=self.now)

    def test_expired_not_yet_valid_and_expired_intermediate(self):
        for pem in (self.cert(start=-2,end=0), self.cert(start=1,end=2),
                    self.cert()+self.cert(start=-2,end=0,ca=True)):
            with self.subTest(pem_length=len(pem)), self.assertRaises(ValueError):
                self.verify(pem, 'pilot.example', now=self.now)

    def test_ca_leaf_and_client_only_usage_rejected(self):
        from cryptography.x509.oid import ExtendedKeyUsageOID
        for pem in (self.cert(ca=True), self.cert(eku=[ExtendedKeyUsageOID.CLIENT_AUTH])):
            with self.assertRaises(ValueError):
                self.verify(pem, 'pilot.example', now=self.now)
        self.verify(self.cert(eku=[ExtendedKeyUsageOID.SERVER_AUTH]), 'pilot.example', now=self.now)

    def test_reject_extra_content_and_excess_chain(self):
        pem = self.cert()
        for value in (b'', b'junk'+pem, pem+b'junk', pem*9):
            with self.assertRaises(ValueError):
                self.verify(value, 'pilot.example', now=self.now)


if __name__ == '__main__':
    unittest.main()
