import sys
import tempfile
import unittest
import uuid
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / 'server'))
from migration_reference_registry import Registry, RegistryRejected


class RegistryTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.path = Path(self.tmp.name) / 'reference.db'
        self.r = Registry.initialize(self.path)
        self.org, self.lineage, self.root = [uuid.uuid4() for _ in range(3)]
        self.c, self.reason = b'c'*32, b'r'*32
        self.args = (self.org,self.lineage,self.c,self.root)

    def approve(self):
        self.r.reserve(*self.args)
        self.r.transition(*self.args,'APPROVED')

    def test_durable_states_and_no_recreation(self):
        self.assertEqual(self.r.state(*self.args[:3]), 'CONFLICT')
        self.approve()
        self.assertEqual(Registry(self.path).state(*self.args[:3]), 'APPROVED')
        with self.assertRaises(FileExistsError): Registry.initialize(self.path)
        self.path.unlink()
        with self.assertRaises(FileNotFoundError): Registry(self.path)
        self.assertFalse(self.path.exists())

    def test_binding_and_terminal_revocation(self):
        self.approve()
        self.assertEqual(self.r.state(self.org,self.lineage,b'x'*32),'CONFLICT')
        with self.assertRaises(RegistryRejected): self.r.reserve(*self.args)
        with self.assertRaises(RegistryRejected): self.r.transition(self.org,self.lineage,self.c,uuid.uuid4(),'REVOKED')
        self.r.transition(*self.args,'REVOKED')
        with self.assertRaises(RegistryRejected): self.r.transition(*self.args,'APPROVED')
        with self.assertRaises(RegistryRejected): self.r.issue_review_ticket(*self.args,self.reason)

    def test_ticket_binding_reopen_and_replay(self):
        self.approve()
        t = self.r.issue_review_ticket(*self.args,self.reason)
        with self.assertRaises(RegistryRejected): self.r.consume_review_ticket(*self.args,t,b'x'*32)
        Registry(self.path).consume_review_ticket(*self.args,t,self.reason)
        with self.assertRaises(RegistryRejected): self.r.consume_review_ticket(*self.args,t,self.reason)

    def test_ticket_expiration_and_clock_rollback(self):
        self.approve()
        with patch('migration_reference_registry.time.time',return_value=100):
            t = self.r.issue_review_ticket(*self.args,self.reason)
        for now in (99,161):
            with patch('migration_reference_registry.time.time',return_value=now):
                with self.assertRaises(RegistryRejected): self.r.consume_review_ticket(*self.args,t,self.reason)

    def test_revocation_invalidates_outstanding_ticket(self):
        self.approve()
        t=self.r.issue_review_ticket(*self.args,self.reason)
        self.r.transition(*self.args,'REVOKED')
        with self.assertRaises(RegistryRejected): self.r.consume_review_ticket(*self.args,t,self.reason)

    def test_concurrent_consume_only_one(self):
        self.approve()
        t=self.r.issue_review_ticket(*self.args,self.reason)
        def attempt(_):
            try:
                Registry(self.path).consume_review_ticket(*self.args,t,self.reason)
                return True
            except RegistryRejected:
                return False
        with ThreadPoolExecutor(max_workers=8) as pool:
            self.assertEqual(sum(pool.map(attempt,range(8))),1)

    def test_reject_permissions_and_symlink(self):
        self.path.chmod(0o644)
        with self.assertRaises(RegistryRejected): Registry(self.path)
        self.path.chmod(0o600)
        alias=self.path.with_name('alias')
        alias.symlink_to(self.path)
        with self.assertRaises(RegistryRejected): Registry(alias)

    def test_audit_failure_rolls_back(self):
        self.approve()
        t=self.r.issue_review_ticket(*self.args,self.reason)
        with patch.object(Registry,'_event',side_effect=RuntimeError('test')):
            with self.assertRaises(RuntimeError): self.r.consume_review_ticket(*self.args,t,self.reason)
        self.r.consume_review_ticket(*self.args,t,self.reason)
