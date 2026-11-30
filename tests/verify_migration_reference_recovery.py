import sys
import tempfile
import unittest
import uuid
from pathlib import Path
from unittest.mock import patch
sys.path.insert(0,str(Path(__file__).resolve().parents[1]/'server'))
from migration_reference_registry import Registry, RegistryAnchor, RegistryRejected
from migration_reference_recovery import RegistryRecoveryReview


class RecoveryTests(unittest.TestCase):
    def setUp(self):
        tmp=tempfile.TemporaryDirectory(); self.addCleanup(tmp.cleanup)
        self.path=Path(tmp.name)/'registry.db'; self.copy=self.path.with_name('candidate.db')
        self.token=None
        def cas(old,new):
            if self.token!=old: return False
            self.token=new; return True
        self.anchor=RegistryAnchor(b'k'*32,lambda:self.token,cas)
        self.registry=Registry.initialize(self.path,anchor=self.anchor)
        self.org,self.lineage,self.root=[uuid.uuid4() for _ in range(3)]
        self.commit=b'c'*32; self.args=(self.org,self.lineage,self.commit,self.root)
        self.registry.reserve(*self.args); self.registry.transition(*self.args,'APPROVED')
        self.review=RegistryRecoveryReview(self.anchor,lambda auth,o,l:self.root if auth=='ok' and (o,l)==self.args[:2] else None)
        self.copy.write_bytes(self.path.read_bytes()); self.copy.chmod(0o600)
    def assess(self,auth='ok',commit=None):
        return self.review.assess(self.copy,self.org,self.lineage,commit or self.commit,auth)
    def test_exact_copy_read_only(self):
        before=self.copy.read_bytes(); token=self.token
        result=self.assess(); self.assertEqual(result.state,'APPROVED'); self.assertFalse(result.ready_for_write)
        self.assertEqual(self.copy.read_bytes(),before); self.assertEqual(self.token,token)
    def test_old_copy_after_revocation_is_rejected(self):
        self.registry.transition(*self.args,'REVOKED')
        with self.assertRaises(RegistryRejected): self.assess()
        self.copy.write_bytes(self.path.read_bytes())
        self.assertEqual(self.assess().state,'REVOKED')
    def test_consumed_ticket_cannot_be_restored(self):
        ticket=self.registry.issue_review_ticket(*self.args,b'r'*32)
        self.copy.write_bytes(self.path.read_bytes())
        self.registry.consume_review_ticket(*self.args,ticket,b'r'*32)
        with self.assertRaises(RegistryRejected): self.assess()
    def test_wrong_actor_scope_or_commitment(self):
        for auth,commit in [('wrong',None),('ok',b'x'*32)]:
            with self.assertRaises(RegistryRejected): self.assess(auth,commit)
        with self.assertRaises(RegistryRejected): self.review.assess(self.copy,uuid.uuid4(),self.lineage,self.commit,'ok')
    def test_missing_or_changed_anchor(self):
        old=self.token; self.token=None
        with self.assertRaises(RegistryRejected): self.assess()
        self.token=old
        with patch.object(self.anchor,'read',side_effect=[old,b'x'*32]):
            with self.assertRaises(RegistryRejected): self.assess()
    def test_reject_sidecar_permissions_and_symlink(self):
        side=Path(str(self.copy)+'-wal'); side.touch()
        with self.assertRaises(RegistryRejected): self.assess()
        side.unlink(); self.copy.chmod(0o644)
        with self.assertRaises(RegistryRejected): self.assess()
        self.copy.unlink(); self.copy.symlink_to(self.path)
        with self.assertRaises(RegistryRejected): self.assess()

    def test_stage_exact_copy_without_replacing_live(self):
        from migration_reference_recovery import RegistryRecoveryStager
        stage=RegistryRecoveryStager(self.anchor,self.review._authorize,lambda auth,seal:auth=='ok' and seal==self.token)
        dest=self.path.with_name('staged.db'); live=self.path.read_bytes(); token=self.token
        result=stage.stage(self.copy,dest,*self.args[:3],'ok')
        self.assertFalse(result.ready_for_write); self.assertEqual(result.anchor_seal,token)
        self.assertEqual(dest.read_bytes(),self.copy.read_bytes()); self.assertEqual(self.path.read_bytes(),live)
        self.assertEqual(Registry(dest,anchor=self.anchor).state(*self.args[:3]),'APPROVED')
        with self.assertRaises(RegistryRejected): stage.stage(self.copy,dest,*self.args[:3],'ok')
        with self.assertRaises(RegistryRejected): stage.stage(self.copy,self.path,*self.args[:3],'ok')
    def test_stage_requires_global_authority_and_current_anchor(self):
        from migration_reference_recovery import RegistryRecoveryStager
        dest=self.path.with_name('staged.db')
        stage=RegistryRecoveryStager(self.anchor,self.review._authorize,lambda *_:False)
        with self.assertRaises(RegistryRejected): stage.stage(self.copy,dest,*self.args[:3],'ok')
        self.assertFalse(dest.exists())
        stage=RegistryRecoveryStager(self.anchor,self.review._authorize,lambda *_:True)
        self.registry.transition(*self.args,'REVOKED')
        with self.assertRaises(RegistryRejected): stage.stage(self.copy,dest,*self.args[:3],'ok')
        self.assertFalse(dest.exists())
    def test_stage_failure_before_publish(self):
        from migration_reference_recovery import RegistryRecoveryStager
        dest=self.path.with_name('staged.db')
        stage=RegistryRecoveryStager(self.anchor,self.review._authorize,lambda *_:True)
        with patch('migration_review_repository.os.link',side_effect=OSError('injected')):
            with self.assertRaises(OSError): stage.stage(self.copy,dest,*self.args[:3],'ok')
        self.assertFalse(dest.exists()); self.assertFalse(list(dest.parent.glob('.review-*')))
    def test_stage_changed_anchor_after_publication_fails_closed(self):
        from migration_reference_recovery import RegistryRecoveryStager
        from migration_review_repository import publish_new
        dest=self.path.with_name('staged.db')
        stage=RegistryRecoveryStager(self.anchor,self.review._authorize,lambda *_:True)
        def advance(*args,**kwargs):
            publish_new(*args,**kwargs); self.registry.transition(*self.args,'REVOKED')
        with patch('migration_review_repository.publish_new',side_effect=advance):
            with self.assertRaises(RegistryRejected): stage.stage(self.copy,dest,*self.args[:3],'ok')
        with self.assertRaises(RegistryRejected): Registry(dest,anchor=self.anchor)
