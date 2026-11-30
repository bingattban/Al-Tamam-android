import hashlib
from contextlib import closing
import sys
import tempfile
import threading
import unittest
import uuid
from pathlib import Path
from cryptography.hazmat.primitives import serialization
from cryptography.hazmat.primitives.asymmetric import rsa
sys.path.insert(0,str(Path(__file__).resolve().parents[1]/'server'))
from migration_reference_authority import DurableReferenceAuthority, AuthorityWitness
from migration_reference_registry import Registry, RegistryRejected
from migration_reference_cutover import RegistryCutover, ActiveRegistry
from migration_reference_keys import ReferenceKeys
from migration_reference_signer import ReferenceSigner, STATE_DOMAIN


class AuthorityTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.key=rsa.generate_private_key(public_exponent=65537,key_size=3072)
        cls.pem=cls.key.private_bytes(serialization.Encoding.PEM,serialization.PrivateFormat.PKCS8,serialization.NoEncryption())
        cls.sp=hashlib.sha256(cls.key.public_key().public_bytes(serialization.Encoding.DER,serialization.PublicFormat.SubjectPublicKeyInfo)).digest()
        cls.rp=ReferenceKeys.repository_fingerprint(b'k'*32)

    def setUp(self):
        tmp=tempfile.TemporaryDirectory(); self.addCleanup(tmp.cleanup)
        self.rootdir=Path(tmp.name); self.control=self.rootdir/'control'; self.control.mkdir(mode=0o700)
        self.data=self.rootdir/'data'; self.data.mkdir(mode=0o700)
        self.path=self.control/'authority.db'; self.identity=DurableReferenceAuthority.provision(self.path,self.sp,self.rp)
        self.a=self.reopen()
        self.live=self.data/'live.db'; self.stage=self.data/'stage.db'
        self.org,self.lineage,self.root=(uuid.uuid4() for _ in range(3)); self.args=(self.org,self.lineage,b'c'*32)
        reg=Registry.initialize(self.live,anchor=self.a.anchor()); reg.reserve(*self.args,self.root)
        self.stage.write_bytes(self.live.read_bytes()); self.stage.chmod(0o600)
        self.lock=RegistryCutover.provision_lock(self.data)
        self.cut=self.coordinator(self.a); self.cut.establish(self.live,*self.args,'ok')
        self.aes=self.data/'aes'; self.rsa=self.data/'rsa'; self.backup=self.data/'backup'
        for p,raw in ((self.aes,b'k'*32),(self.rsa,self.pem),(self.backup,b'k'*32)):
            p.write_bytes(raw); p.chmod(0o600)

    def reopen(self): return DurableReferenceAuthority(self.path,self.identity,self.sp,self.rp)
    def coordinator(self,a): return a.cutover(self.data,self.lock,lambda auth,*_:self.root if auth=='ok' else None,lambda auth,*_:auth=='ok')
    def keys(self): return ReferenceKeys(self.aes,self.rp,self.rsa,self.sp,authority=self.reopen())
    def revoke(self,purpose,pin,auth='ok'): self.a.revoke_key(purpose,pin,auth,lambda auth,*_:auth=='ok')
    def restore(self,auth='ok',candidate=None): ReferenceKeys.recover_missing(self.reopen(),'repository',self.aes,candidate or self.backup,auth,lambda auth,*_:auth=='ok')

    def test_reopen_preserves_seal_route_and_generation(self):
        old=self.cut.open_active(); self.cut.cutover(self.stage,*self.args,'ok')
        other=self.reopen(); self.assertEqual(other.read_route().generation,2)
        self.assertEqual(other.read_seal(),self.a.read_seal())
        with self.assertRaises(RegistryRejected): old.state(*self.args)
        self.assertEqual(self.coordinator(other).open_active().state(*self.args),'RESERVED')
        self.coordinator(other).open_active().transition(*self.args,self.root,'APPROVED')
        with self.assertRaises(RegistryRejected): self.cut.cutover(self.live,*self.args,'ok')

    def test_concurrent_cas_only_one_winner(self):
        before=self.a.read_seal(); outcomes=[]; barrier=threading.Barrier(2)
        def worker(value):
            b=self.reopen(); barrier.wait(); outcomes.append(b.advance_seal(before,value))
        threads=[threading.Thread(target=worker,args=(v*32,)) for v in (b'x',b'y')]
        for t in threads:t.start()
        for t in threads:t.join(10)
        self.assertEqual(sorted(outcomes),[False,True])

    def test_missing_or_replaced_authority_never_initializes(self):
        original=self.path.read_bytes(); self.path.rename(self.control/'old.db')
        with self.assertRaises(FileNotFoundError): self.reopen()
        self.path.write_bytes(original); self.path.chmod(0o600)
        with self.assertRaises(RegistryRejected): self.reopen()
        with self.assertRaises(FileExistsError): DurableReferenceAuthority.provision(self.path,self.sp,self.rp)

    def test_wrong_pins_and_route_generation_rejected(self):
        with self.assertRaises(RegistryRejected): DurableReferenceAuthority(self.path,self.identity,b'x'*32,self.rp)
        old=self.a.read_route()
        with self.assertRaises(RegistryRejected):self.a.advance_route(old,ActiveRegistry(old.path,old.device,old.inode,1))
        with self.assertRaises(RegistryRejected):self.a.advance_seal(self.a.read_seal(),None)

    def test_revocation_blocks_existing_repository_and_restart(self):
        keys=self.keys(); ids=(self.org,self.lineage,self.root); raw=b'ATR1'+b''.join(x.bytes for x in ids)+b'data'
        repo=keys.open_repository(self.data,{ids:hashlib.sha256(raw).digest()});repo.provision(*ids,raw)
        with self.assertRaises(RegistryRejected):self.revoke('repository',self.rp,'no')
        self.assertEqual(repo(*ids),raw); self.revoke('repository',self.rp)
        with self.assertRaises(RegistryRejected):repo(*ids)
        with self.assertRaises(RegistryRejected):self.keys()
        with self.assertRaises(RegistryRejected):self.revoke('repository',self.rp)
        self.reopen().require_key('signer',self.sp)

    def test_signer_revocation_blocks_existing_signer_without_event(self):
        keys=self.keys(); signer=ReferenceSigner(self.cut.open_active(),keys.signer_key(),lambda *_:self.root,key_guard=keys.signer_key)
        req=STATE_DOMAIN+self.org.bytes+self.lineage.bytes+b'c'*32+b'n'*32
        self.assertEqual(signer.state(req,'ok')[0],'RESERVED'); before=self.a.read_seal()
        self.revoke('signer',self.sp)
        with self.assertRaises(RegistryRejected):signer.state(req,'ok')
        self.assertEqual(self.a.read_seal(),before)
        with self.assertRaises(RegistryRejected):self.reopen().require_key('signer',self.sp)

    def test_restore_only_identical_nonrevoked_missing_key(self):
        with self.assertRaises(RegistryRejected):self.restore() # no overwrite
        self.aes.unlink()
        with self.assertRaises(RegistryRejected):self.restore('no')
        wrong=self.data/'wrong';wrong.write_bytes(b'x'*32);wrong.chmod(0o600)
        with self.assertRaises(RegistryRejected):self.restore(candidate=wrong)
        self.assertFalse(self.aes.exists());self.restore();self.assertEqual(self.keys().repository_key(),b'k'*32)
        self.aes.unlink();self.revoke('repository',self.rp)
        with self.assertRaises(RegistryRejected):self.restore()
        self.assertFalse(self.aes.exists())

    def test_signer_recovery_preserves_pin(self):
        self.rsa.rename(self.data/'rsa-backup')
        ReferenceKeys.recover_missing(self.a,'signer',self.rsa,self.data/'rsa-backup','ok',lambda *_:True)
        self.assertEqual(self.keys().signer_key().public_key().public_numbers(),self.key.public_key().public_numbers())


class WitnessTests(unittest.TestCase):
    def setUp(self):
        tmp=tempfile.TemporaryDirectory(); self.addCleanup(tmp.cleanup)
        self.path=Path(tmp.name)/'authority.db'; self.value=None; self.mode='ok'; self.calls=0
        self.witness=AuthorityWitness(self.read,self.cas)
        self.sp=b's'*32; self.rp=b'r'*32
        self.identity=DurableReferenceAuthority.provision(self.path,self.sp,self.rp,witness=self.witness)
    def read(self):
        if self.mode=='offline': raise OSError('unavailable')
        return self.value
    def cas(self, old, new):
        self.calls+=1
        if self.value!=old or self.mode=='reject': return False
        self.value=new
        if self.mode=='ambiguous': raise OSError('lost response')
        return True
    def open(self): return DurableReferenceAuthority(self.path,self.identity,self.sp,self.rp,witness=self.witness)
    def test_same_inode_rollback_of_revocation_is_rejected(self):
        old=self.path.read_bytes(); self.open().revoke_key('signer',self.sp,'ok',lambda *_:True)
        self.path.write_bytes(old)
        self.assertEqual(DurableReferenceAuthority._identity(self.path),self.identity)
        with self.assertRaises(RegistryRejected): self.open()
    def test_guarded_mode_cannot_open_as_legacy(self):
        with self.assertRaises(RegistryRejected): DurableReferenceAuthority(self.path,self.identity,self.sp,self.rp)
    def test_reopen_and_read_does_not_advance(self):
        self.open().advance_seal(None,b'v'*32); count=self.calls
        self.assertEqual(self.open().read_seal(),b'v'*32); self.assertEqual(self.calls,count)
    def test_cas_rejection_rolls_back_local_change(self):
        a=self.open(); self.mode='reject'
        with self.assertRaises(RegistryRejected): a.advance_seal(None,b'v'*32)
        self.mode='ok'; self.assertIsNone(self.open().read_seal())
    def test_ambiguous_cas_blocks_until_independent_recovery(self):
        a=self.open(); self.mode='ambiguous'
        with self.assertRaises(OSError): a.advance_seal(None,b'v'*32)
        self.mode='ok'
        with self.assertRaises(RegistryRejected): self.open()
    def test_unavailable_or_missing_witness_rejects(self):
        self.mode='offline'
        with self.assertRaises(OSError): self.open()
        self.mode='ok'; self.value=None
        with self.assertRaises(RegistryRejected): self.open()
    def test_provision_rejects_existing_witness(self):
        with self.assertRaises(RegistryRejected): DurableReferenceAuthority.provision(self.path.parent/'other.db',self.sp,self.rp,witness=self.witness)
        self.assertFalse((self.path.parent/'other.db').exists())


class PreparedRecoveryTests(unittest.TestCase):
    def setUp(self):
        from migration_reference_authority import AuthorityRecoveryJournal
        tmp=tempfile.TemporaryDirectory(); self.addCleanup(tmp.cleanup)
        self.root=Path(tmp.name); self.control=self.root/'authority'; self.control.mkdir(mode=0o700)
        self.escrow=self.root/'prepared'; self.escrow.mkdir(mode=0o700)
        self.path=self.control/'authority.db'; self.sp=b's'*32; self.rp=b'r'*32
        self.value=None; self.mode='ok'; self.calls=0
        self.journal=AuthorityRecoveryJournal(self.escrow)
        self.witness=AuthorityWitness(lambda:self.value,self.cas,recovery_journal=self.journal)
        self.identity=DurableReferenceAuthority.provision(self.path,self.sp,self.rp,witness=self.witness)
    def cas(self,old,new):
        self.calls+=1
        if self.value!=old or self.mode=='reject': return False
        self.value=new
        if self.mode=='lost': raise OSError('lost response')
        return True
    def open(self): return DurableReferenceAuthority(self.path,self.identity,self.sp,self.rp,witness=self.witness)
    def recover(self,auth='ok',authorize=None):
        return DurableReferenceAuthority.recover_prepared(self.path,self.identity,self.sp,self.rp,witness=self.witness,authentication=auth,authorize=authorize or (lambda auth,_:auth=='ok'))
    def lost_revoke(self):
        a=self.open(); self.mode='lost'
        with self.assertRaises(OSError): a.revoke_key('signer',self.sp,'ok',lambda *_:True)
        self.mode='ok'
        with self.assertRaises(RegistryRejected): self.open()
    def test_lost_response_recovers_exact_revocation_without_cas(self):
        self.lost_revoke(); count=self.calls; seal=self.value
        recovered=self.recover(); self.assertEqual(self.value,seal); self.assertEqual(self.calls,count)
        with self.assertRaises(RegistryRejected): recovered.require_key('signer',self.sp)
        self.open().require_key('repository',self.rp)
        with self.assertRaises(RegistryRejected): self.recover()
    def test_cas_rejected_candidate_cannot_be_applied(self):
        a=self.open(); before=self.value; self.mode='reject'
        with self.assertRaises(RegistryRejected): a.advance_seal(None,b'x'*32)
        self.mode='ok'; self.assertEqual(self.value,before); self.assertIsNone(self.open().read_seal())
        with self.assertRaises(RegistryRejected): self.recover()
    def test_unauthorized_repair_does_not_change_file(self):
        self.lost_revoke(); before=self.path.read_bytes()
        with self.assertRaises(RegistryRejected): self.recover('no')
        self.assertEqual(self.path.read_bytes(),before)
    def test_missing_or_tampered_prepared_record_blocks(self):
        self.lost_revoke(); p=self.journal._path(self.value); raw=p.read_bytes(); p.unlink()
        with self.assertRaises(FileNotFoundError): self.recover()
        p.write_bytes(raw.replace(b',1,0]',b',0,0]')); p.chmod(0o600)
        with self.assertRaises(RegistryRejected): self.recover()
    def test_witness_changes_during_authorization(self):
        self.lost_revoke(); before=self.path.read_bytes(); count=0
        def authorize(*_):
            nonlocal count
            count+=1
            if count==2: self.value=b'z'*32
            return True
        with self.assertRaises(RegistryRejected): self.recover(authorize=authorize)
        self.assertEqual(self.path.read_bytes(),before)
    def test_prepare_failure_prevents_external_cas(self):
        a=self.open(); count=self.calls; self.escrow.rename(self.root/'old'); self.escrow.mkdir(mode=0o700)
        with self.assertRaises(RegistryRejected): a.advance_seal(None,b'x'*32)
        self.assertEqual(self.calls,count); self.assertIsNone(self.open().read_seal())
    def test_requires_journal_and_restarts(self):
        with self.assertRaises(RegistryRejected): DurableReferenceAuthority(self.path,self.identity,self.sp,self.rp,witness=AuthorityWitness(lambda:self.value,self.cas))
        self.lost_revoke()
        from migration_reference_authority import AuthorityRecoveryJournal
        self.witness=AuthorityWitness(lambda:self.value,self.cas,recovery_journal=AuthorityRecoveryJournal(self.escrow))
        self.recover()
        with self.assertRaises(RegistryRejected): self.open().require_key('signer',self.sp)
    def test_schema_drift_rejects_candidate(self):
        import sqlite3
        self.lost_revoke()
        with closing(sqlite3.connect(self.path)) as db, db: db.execute('CREATE TABLE unexpected(x)')
        with self.assertRaises(RegistryRejected): self.recover()
