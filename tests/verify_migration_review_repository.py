import hashlib
import sys
import tempfile
import unittest
import uuid
from pathlib import Path
from unittest.mock import patch
from concurrent.futures import ThreadPoolExecutor
sys.path.insert(0,str(Path(__file__).resolve().parents[1]/'server'))
from migration_review_repository import ReviewBundleRepository
from migration_reference_registry import RegistryRejected
from migration_review_bridge import JvmReviewBridge


class RepositoryTests(unittest.TestCase):
    def setUp(self):
        tmp=tempfile.TemporaryDirectory(); self.addCleanup(tmp.cleanup)
        self.dir=Path(tmp.name)
        self.ids=tuple(uuid.uuid4() for _ in range(3))
        self.raw=b'ATR1'+b''.join(x.bytes for x in self.ids)+b'original documents and snapshot'
        self.pins={self.ids:hashlib.sha256(self.raw).digest()}
        self.repo=ReviewBundleRepository(self.dir,b'k'*32,self.pins)
    def provision(self): self.repo.provision(*self.ids,self.raw)
    def test_reopen_encrypted_and_exact(self):
        self.provision(); file=next(self.dir.glob('*.enc'))
        self.assertNotIn(b'original documents',file.read_bytes())
        self.assertEqual(file.stat().st_mode & 0o777,0o600)
        self.assertEqual(ReviewBundleRepository(self.dir,b'k'*32,self.pins)(*self.ids),self.raw)
    def test_wrong_pin_and_scope(self):
        with self.assertRaises(RegistryRejected): self.repo.provision(*self.ids,self.raw+b'x')
        with self.assertRaises(RegistryRejected): self.repo(uuid.uuid4(),*self.ids[1:])
        self.pins[self.ids]=hashlib.sha256(self.raw+b'x').digest()
        self.provision() # original immutable configuration
    def test_no_overwrite_or_auto_creation(self):
        with self.assertRaises(FileNotFoundError): self.repo(*self.ids)
        self.assertFalse(list(self.dir.iterdir()))
        self.provision()
        with self.assertRaises(RegistryRejected): self.provision()
    def test_tamper_wrong_key_and_permission(self):
        self.provision(); f=next(self.dir.glob('*.enc')); raw=f.read_bytes()
        with self.assertRaises(RegistryRejected): ReviewBundleRepository(self.dir,b'z'*32,self.pins)(*self.ids)
        f.write_bytes(raw[:-1]+bytes([raw[-1]^1]))
        with self.assertRaises(RegistryRejected): self.repo(*self.ids)
        f.write_bytes(raw); f.chmod(0o644)
        with self.assertRaises(RegistryRejected): self.repo(*self.ids)
    def test_reject_symlink_and_hardlink(self):
        self.provision(); f=next(self.dir.glob('*.enc')); other=self.dir/'other'; f.rename(other); f.symlink_to(other)
        with self.assertRaises(OSError): self.repo(*self.ids)
        f.unlink(); f.hardlink_to(other)
        with self.assertRaises(RegistryRejected): self.repo(*self.ids)
    def test_concurrent_provision_only_one(self):
        def try_once(_):
            try: self.provision(); return True
            except (RegistryRejected,FileExistsError): return False
        with ThreadPoolExecutor(max_workers=8) as pool: results=list(pool.map(try_once,range(8)))
        self.assertEqual(sum(results),1); self.assertEqual(self.repo(*self.ids),self.raw)
        self.assertEqual(len(list(self.dir.iterdir())),1)
    def test_failed_publication_cleans_temporary(self):
        with patch('migration_review_repository.os.link',side_effect=OSError('injected')):
            with self.assertRaises(OSError): self.provision()
        self.assertFalse(list(self.dir.iterdir()))
