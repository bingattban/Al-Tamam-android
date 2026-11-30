import sys
import hashlib
import threading
import tempfile
import unittest
import uuid
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
from unittest.mock import patch
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import padding, rsa

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / 'server'))
from migration_reference_registry import Registry, RegistryRejected, RegistryAnchor
from migration_reference_signer import ReferenceSigner, STATE_DOMAIN, RECOVERY_DOMAIN, DECISION_DOMAIN


class SignerTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.key = rsa.generate_private_key(public_exponent=65537, key_size=3072)

    def setUp(self):
        tmp = tempfile.TemporaryDirectory(); self.addCleanup(tmp.cleanup)
        self.reg = Registry.initialize(Path(tmp.name) / 'ref.db')
        self.org, self.lineage, self.root = (uuid.uuid4() for _ in range(3))
        self.commit, self.reason = b'c'*32, b'r'*32
        self.args = (self.org, self.lineage, self.commit, self.root)
        self.reg.reserve(*self.args)
        self.signer = ReferenceSigner(self.reg, self.key, lambda auth, org, lineage: self.root if auth == 'verified' and (org,lineage)==(self.org,self.lineage) else None)

    def request(self, domain, extra=b'', commit=None):
        return domain+self.org.bytes+self.lineage.bytes+(commit or self.commit)+b'n'*32+extra

    def verify(self, request, payload, signature):
        self.key.public_key().verify(signature, request+payload, padding.PKCS1v15(), hashes.SHA256())

    def ticket(self):
        self.reg.transition(*self.args, 'APPROVED')
        ticket = self.reg.issue_review_ticket(*self.args, self.reason)
        return self.request(RECOVERY_DOMAIN, self.root.bytes+ticket.bytes+self.reason)

    def test_current_state_and_binding(self):
        req=self.request(STATE_DOMAIN)
        for state, wire in [('RESERVED',1),('APPROVED',2),('REVOKED',3)]:
            if state!='RESERVED': self.reg.transition(*self.args,state)
            actual,sig=self.signer.state(req,'verified'); self.assertEqual(actual,state); self.verify(req,bytes([wire]),sig)
        bad=self.request(STATE_DOMAIN,commit=b'x'*32)
        actual,sig=self.signer.state(bad,'verified'); self.assertEqual(actual,'CONFLICT'); self.verify(bad,b'\x04',sig)

    def test_scope_auth_and_malformed(self):
        req=self.request(STATE_DOMAIN)
        for invalid in [req[:-1],req+b'x',b'x'+req[1:],bytearray(req),STATE_DOMAIN+bytes(16)+req[len(STATE_DOMAIN)+16:]]:
            with self.assertRaises(RegistryRejected): self.signer.state(invalid,'verified')
        with self.assertRaises(RegistryRejected): self.signer.state(req,'wrong')
        other=ReferenceSigner(self.reg,self.key,lambda *_: uuid.uuid4())
        with self.assertRaises(RegistryRejected): other.state(req,'verified')

    def test_recovery_single_use_and_exact_wire(self):
        req=self.ticket(); sig=self.signer.recovery(req,'verified'); self.verify(req,b'\x01',sig)
        with self.assertRaises(RegistryRejected): self.signer.recovery(req,'verified')

    def test_recovery_wrong_reason_actor_and_revocation(self):
        req=self.ticket()
        for bad in [req[:-1]+b'x',req[:-64]+uuid.uuid4().bytes+req[-48:]]:
            with self.assertRaises(RegistryRejected): self.signer.recovery(bad,'verified')
        self.reg.transition(*self.args,'REVOKED')
        with self.assertRaises(RegistryRejected): self.signer.recovery(req,'verified')

    def test_rollback_no_signature_or_consumption(self):
        req=self.ticket()
        with patch.object(self.reg,'_event',side_effect=RuntimeError('test')):
            with self.assertRaises(RuntimeError): self.signer.recovery(req,'verified')
        with patch.object(self.signer,'_sign',side_effect=RuntimeError('test')):
            with self.assertRaises(RuntimeError): self.signer.recovery(req,'verified')
        self.verify(req,b'\x01',self.signer.recovery(req,'verified'))

    def test_concurrent_ticket_and_expired(self):
        req=self.ticket()
        with patch('migration_reference_signer.time.time',return_value=0):
            with self.assertRaises(RegistryRejected): self.signer.recovery(req,'verified')
        def attempt(_):
            try: return self.signer.recovery(req,'verified')
            except RegistryRejected: return None
        with ThreadPoolExecutor(max_workers=6) as pool: results=list(pool.map(attempt,range(6)))
        self.assertEqual(sum(x is not None for x in results),1)

    def test_decision_review_exact_authority_observation_and_scope(self):
        req = self.request(DECISION_DOMAIN, self.root.bytes)
        def verified(org, lineage, actor):
            self.assertEqual((org,lineage,actor),(self.org,self.lineage,self.root))
            return self.commit
        for state in ('RESERVED','APPROVED'):
            if state == 'APPROVED': self.reg.transition(*self.args,state)
            self.verify(req,b'\x01',self.signer.decision_review(req,'verified',verified_review=verified))
            self.assertEqual(self.reg.state(*self.args[:3]),state)
        for bad in (req[:-1], req+b'x', self.request(DECISION_DOMAIN,uuid.uuid4().bytes), self.request(DECISION_DOMAIN,self.root.bytes,commit=b'x'*32)):
            with self.assertRaises(RegistryRejected): self.signer.decision_review(bad,'verified',verified_review=verified)
        for wrong in (None, lambda *_: b'x'*32, lambda *_: self.commit[:-1]):
            with self.assertRaises(RegistryRejected): self.signer.decision_review(req,'verified',verified_review=wrong)
        with self.assertRaises(RegistryRejected): self.signer.decision_review(req,'wrong',verified_review=verified)
        self.reg.transition(*self.args,'REVOKED')
        with self.assertRaises(RegistryRejected): self.signer.decision_review(req,'verified',verified_review=verified)

    def test_decision_review_rejects_failed_audit_or_signature(self):
        req = self.request(DECISION_DOMAIN,self.root.bytes)
        verified = lambda *_: self.commit
        for obj, name in ((self.reg,'_event'),(self.signer,'_sign')):
            with patch.object(obj,name,side_effect=RuntimeError('test')):
                with self.assertRaises(RuntimeError): self.signer.decision_review(req,'verified',verified_review=verified)
        self.verify(req,b'\x01',self.signer.decision_review(req,'verified',verified_review=verified))


class AnchoredSignerTests(SignerTests):
    # Run the original scenarios against the anchored transaction path too.
    def setUp(self):
        super().setUp()
        self.token = None
        self.lock = threading.Lock()
        self.path = self.reg.path.with_name('anchored.db')
        pin = hashlib.sha256(self.key.public_key().public_bytes(
            serialization.Encoding.DER, serialization.PublicFormat.SubjectPublicKeyInfo)).digest()
        def read():
            with self.lock: return self.token
        def cas(expected, replacement):
            with self.lock:
                if self.token != expected: return False
                self.token = replacement
                return True
        self.anchor = RegistryAnchor(pin, read, cas)
        self.reg = Registry.initialize(self.path, anchor=self.anchor)
        self.reg.reserve(*self.args)
        self.signer = ReferenceSigner(self.reg,self.key,lambda auth,org,lineage: self.root if auth == 'verified' and (org,lineage)==(self.org,self.lineage) else None)

    def test_rollback_to_approved_after_revocation_is_blocked(self):
        req = self.ticket()
        old = self.path.read_bytes()
        self.reg.transition(*self.args,'REVOKED')
        self.path.write_bytes(old)
        with self.assertRaises(RegistryRejected): Registry(self.path,anchor=self.anchor)
        with self.assertRaises(RegistryRejected): self.signer.recovery(req,'verified')
        with self.assertRaises(RegistryRejected): self.signer.state(self.request(STATE_DOMAIN),'verified')

    def test_replayed_consumed_ticket_from_old_backup_is_blocked(self):
        req = self.ticket(); old = self.path.read_bytes()
        self.signer.recovery(req,'verified')
        self.path.write_bytes(old)
        with self.assertRaises(RegistryRejected): self.signer.recovery(req,'verified')

    def test_key_substitution_missing_anchor_and_reprovision_rejected(self):
        wrong = rsa.generate_private_key(public_exponent=65537,key_size=3072)
        with self.assertRaises(RegistryRejected): ReferenceSigner(self.reg,wrong,lambda *_: self.root)
        with self.assertRaises(RegistryRejected): Registry.initialize(self.path.with_name('new.db'),anchor=self.anchor)
        with self.assertRaises(RegistryRejected): Registry(self.path)
        self.token = None
        with self.assertRaises(RegistryRejected): Registry(self.path,anchor=self.anchor)

    def test_external_cas_failure_or_ambiguous_advance(self):
        req = self.ticket()
        old = self.token
        with patch.object(self.anchor,'compare_and_swap',return_value=False):
            with self.assertRaises(RegistryRejected): self.signer.recovery(req,'verified')
        self.assertEqual(self.token,old)
        def ambiguous(expected,new):
            self.token = new
            raise OSError('lost response')
        with patch.object(self.anchor,'compare_and_swap',side_effect=ambiguous):
            with self.assertRaises(OSError): self.signer.recovery(req,'verified')
        with self.assertRaises(RegistryRejected): self.signer.recovery(req,'verified')

    def test_external_read_failure_blocks_signature(self):
        with patch.object(self.anchor,'read',side_effect=OSError('offline')):
            with self.assertRaises(OSError): self.signer.state(self.request(STATE_DOMAIN),'verified')
