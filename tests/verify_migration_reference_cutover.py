import hashlib
import sys
import tempfile
import threading
import unittest
import uuid
from pathlib import Path
from cryptography.hazmat.primitives import serialization
from cryptography.hazmat.primitives.asymmetric import rsa
sys.path.insert(0,str(Path(__file__).resolve().parents[1]/'server'))
from migration_reference_registry import Registry, RegistryAnchor, RegistryRejected
from migration_reference_cutover import RegistryCutover
from migration_reference_keys import ReferenceKeys
from migration_reference_signer import ReferenceSigner, STATE_DOMAIN


class CutoverTests(unittest.TestCase):
    def setUp(self):
        tmp=tempfile.TemporaryDirectory(); self.addCleanup(tmp.cleanup)
        self.dir=Path(tmp.name); self.live=self.dir/'live.db'; self.stage=self.dir/'stage.db'
        self.seal=None; self.route=None
        def cas(old,new):
            if self.seal!=old:return False
            self.seal=new;return True
        def route_cas(old,new):
            if self.route!=old:return False
            self.route=new;return True
        self.anchor=RegistryAnchor(b'k'*32,lambda:self.seal,cas)
        reg=Registry.initialize(self.live,anchor=self.anchor)
        self.org,self.lineage,self.root=[uuid.uuid4() for _ in range(3)]
        self.args=(self.org,self.lineage,b'c'*32); reg.reserve(*self.args,self.root)
        self.stage.write_bytes(self.live.read_bytes());self.stage.chmod(0o600)
        self.lock_id=RegistryCutover.provision_lock(self.dir)
        self.coordinator=RegistryCutover(self.dir,self.anchor,lambda:self.route,route_cas,self.lock_id,
            lambda auth,o,l:self.root if auth in ('ok','scope') and (o,l)==self.args[:2] else None,
            lambda auth,old,new,seal:auth=='ok' and seal==self.seal)
        self.coordinator.establish(self.live,*self.args,'ok')
    def test_cutover_disables_old_instance_and_keeps_files(self):
        old=self.coordinator.open_active(); before=self.live.read_bytes()
        new=self.coordinator.cutover(self.stage,*self.args,'ok')
        self.assertEqual(new.generation,2)
        with self.assertRaises(RegistryRejected):old.state(*self.args)
        self.assertEqual(self.coordinator.open_active().state(*self.args),'RESERVED')
        self.assertEqual(self.live.read_bytes(),before)
        self.coordinator.open_active().transition(*self.args,self.root,'APPROVED')
        with self.assertRaises(RegistryRejected):self.coordinator.cutover(self.live,*self.args,'ok')
    def test_stale_generation_never_reactivated_when_returning_to_same_path(self):
        old=self.coordinator.open_active()
        self.coordinator.cutover(self.stage,*self.args,'ok')
        self.coordinator.cutover(self.live,*self.args,'ok')
        with self.assertRaises(RegistryRejected):old.state(*self.args)
        self.assertEqual(self.coordinator.open_active().state(*self.args),'RESERVED')
        self.assertEqual(self.route.generation,3)
    def test_scope_only_not_authorized_and_no_reestablish(self):
        before=self.route
        with self.assertRaises(RegistryRejected):self.coordinator.cutover(self.stage,*self.args,'scope')
        with self.assertRaises(RegistryRejected):self.coordinator.establish(self.stage,*self.args,'ok')
        self.assertEqual(self.route,before)
    def test_busy_worker_blocks_cutover(self):
        worker=self.coordinator.open_active(); entered=threading.Event(); release=threading.Event()
        errors=[]
        def hold():
            try:
                with worker._transaction():entered.set();release.wait(5)
            except BaseException as e:errors.append(e)
        t=threading.Thread(target=hold); t.start()
        try:
            self.assertTrue(entered.wait(3))
            with self.assertRaises(BlockingIOError):self.coordinator.cutover(self.stage,*self.args,'ok')
        finally:release.set();t.join(5)
        self.assertFalse(errors); self.coordinator.cutover(self.stage,*self.args,'ok')
    def test_missing_active_file_can_recover_but_missing_route_cannot(self):
        self.live.unlink()
        with self.assertRaises(FileNotFoundError):self.coordinator.open_active()
        self.coordinator.cutover(self.stage,*self.args,'ok'); self.assertEqual(self.route.generation,2)
        self.route=None
        with self.assertRaises(RegistryRejected):self.coordinator.open_active()
    def test_lock_substitution_and_candidate_substitution(self):
        old=self.coordinator.open_active(); lock=self.dir/'registry-route.lock'; lock.rename(self.dir/'saved.lock')
        lock.touch(mode=0o600)
        with self.assertRaises(RegistryRejected):old.state(*self.args)
        lock.unlink();(self.dir/'saved.lock').rename(lock)
        raw=self.live.read_bytes(); self.live.rename(self.dir/'saved.db');self.live.write_bytes(raw);self.live.chmod(0o600)
        with self.assertRaises(RegistryRejected):old.state(*self.args)
    def test_cas_rejected_and_ambiguous_result(self):
        old=self.route
        self.coordinator._cas=lambda *_:False
        with self.assertRaises(RegistryRejected):self.coordinator.cutover(self.stage,*self.args,'ok')
        self.assertEqual(self.route,old)
        def ambiguous(_,new):self.route=new;raise OSError('lost response')
        worker=self.coordinator.open_active();self.coordinator._cas=ambiguous
        with self.assertRaises(OSError):self.coordinator.cutover(self.stage,*self.args,'ok')
        with self.assertRaises(RegistryRejected):worker.state(*self.args)
        self.assertEqual(self.coordinator.open_active().state(*self.args),'RESERVED')


class KeyTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.key=rsa.generate_private_key(public_exponent=65537,key_size=3072)
        cls.other=rsa.generate_private_key(public_exponent=65537,key_size=3072)
    def setUp(self):
        tmp=tempfile.TemporaryDirectory();self.addCleanup(tmp.cleanup)
        self.dir=Path(tmp.name); self.aes=self.dir/'aes'; self.rsa=self.dir/'rsa'
        self.aes.write_bytes(b'k'*32);self.aes.chmod(0o600)
        self.write_rsa(self.key)
        self.pin=hashlib.sha256(self.key.public_key().public_bytes(serialization.Encoding.DER,serialization.PublicFormat.SubjectPublicKeyInfo)).digest()
        self.keys=ReferenceKeys(self.aes,ReferenceKeys.repository_fingerprint(b'k'*32),self.rsa,self.pin,b'pass')
    def write_rsa(self,key):
        self.rsa.write_bytes(key.private_bytes(serialization.Encoding.PEM,serialization.PrivateFormat.PKCS8,serialization.BestAvailableEncryption(b'pass')));self.rsa.chmod(0o600)
    def test_repository_stops_on_key_loss_or_change(self):
        ids=tuple(uuid.uuid4() for _ in range(3));raw=b'ATR1'+b''.join(x.bytes for x in ids)+b'data'
        repo=self.keys.open_repository(self.dir,{ids:hashlib.sha256(raw).digest()});repo.provision(*ids,raw)
        self.assertEqual(repo(*ids),raw);self.aes.unlink()
        with self.assertRaises(FileNotFoundError):repo(*ids)
        self.assertFalse(self.aes.exists()); self.aes.write_bytes(b'x'*32);self.aes.chmod(0o600)
        with self.assertRaises(RegistryRejected):repo(*ids)
    def test_signer_stops_and_rolls_back_on_key_substitution(self):
        seal=[None]
        def cas(old,new):
            if old!=seal[0]:return False
            seal[0]=new;return True
        anchor=RegistryAnchor(self.pin,lambda:seal[0],cas)
        reg=Registry.initialize(self.dir/'ref.db',anchor=anchor)
        o,l,a=(uuid.uuid4() for _ in range(3));c=b'c'*32;reg.reserve(o,l,c,a)
        signer=ReferenceSigner(reg,self.keys.signer_key(),lambda *_:a,key_guard=self.keys.signer_key)
        req=STATE_DOMAIN+o.bytes+l.bytes+c+b'n'*32
        before=seal[0];self.write_rsa(self.other)
        with self.assertRaises(RegistryRejected):signer.state(req,'ok')
        self.assertEqual(seal[0],before)
        self.write_rsa(self.key); self.assertEqual(signer.state(req,'ok')[0],'RESERVED')
        self.rsa.unlink();before=seal[0]
        with self.assertRaises(FileNotFoundError):signer.state(req,'ok')
        self.assertEqual(seal[0],before)
    def test_bad_password_permissions_and_pins(self):
        with self.assertRaises(ValueError):ReferenceKeys(self.aes,ReferenceKeys.repository_fingerprint(b'k'*32),self.rsa,self.pin,b'wrong')
        self.aes.chmod(0o644)
        with self.assertRaises(RegistryRejected):self.keys.repository_key()
        self.aes.chmod(0o600)
        with self.assertRaises(RegistryRejected):ReferenceKeys(self.aes,b'x'*32,self.rsa,self.pin,b'pass')
