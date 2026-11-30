"""Real process termination and restart on disposable SQLite files.

The witness is a separate durable SQLite fixture, NOT a production trust
service or independently administered rollback domain. No network or keys.
"""
import os
import sqlite3
import subprocess
import sys
import tempfile
import unittest
from contextlib import closing
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / 'server'))
from migration_reference_authority import (AuthorityRecoveryJournal,
    AuthorityWitness, DurableReferenceAuthority)
from migration_reference_registry import RegistryRejected

SP, RP = b's' * 32, b'r' * 32


class DiskWitnessFixture:
    def __init__(self, root, crash=None):
        self.path = root / 'witness' / 'state.db'
        self.crash = crash

    def initialize(self):
        with closing(sqlite3.connect(self.path)) as db, db:
            db.execute('CREATE TABLE witness (id INTEGER PRIMARY KEY CHECK(id=1), seal BLOB)')
            db.execute('INSERT INTO witness VALUES (1,NULL)')

    def connect(self):
        return sqlite3.connect(self.path.as_uri() + '?mode=rw', uri=True, timeout=5)

    def read(self):
        with closing(self.connect()) as db:
            return db.execute('SELECT seal FROM witness WHERE id=1').fetchone()[0]

    def cas(self, old, new):
        if self.crash == 'before-cas':
            os._exit(71)
        with closing(self.connect()) as db, db:
            db.execute('PRAGMA synchronous=FULL')
            db.execute('BEGIN IMMEDIATE')
            if db.execute('SELECT seal FROM witness WHERE id=1').fetchone()[0] != old:
                return False
            db.execute('UPDATE witness SET seal=? WHERE id=1', (new,))
        if self.crash == 'after-cas':
            os._exit(72)
        return True

    def witness(self, root):
        return AuthorityWitness(self.read, self.cas,
            recovery_journal=AuthorityRecoveryJournal(root / 'prepared'))


def open_authority(root, identity, crash=None):
    fixture = DiskWitnessFixture(root, crash)
    return DurableReferenceAuthority(root / 'authority' / 'state.db', identity,
        SP, RP, witness=fixture.witness(root))


def worker(root, identity, crash):
    authority = open_authority(root, identity, crash)
    if crash.startswith('race-'):
        value = crash[-1].encode() * 32
        os._exit(0 if authority.advance_seal(None, value) else 10)
    authority.revoke_key('signer', SP, 'test', lambda *_: True)
    if crash == 'after-commit':
        os._exit(73)
    raise AssertionError('expected injected process termination')


class AuthorityProcessRecoveryTests(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        for name in ('authority', 'prepared', 'witness'):
            (self.root / name).mkdir(mode=0o700)
        self.fixture = DiskWitnessFixture(self.root)
        self.fixture.initialize()
        self.path = self.root / 'authority' / 'state.db'
        self.identity = DurableReferenceAuthority.provision(self.path, SP, RP,
            witness=self.fixture.witness(self.root))

    def kill_worker(self, mode, code):
        result = subprocess.run([sys.executable, __file__, '--worker', str(self.root),
            str(self.identity[0]), str(self.identity[1]), mode],
            capture_output=True, timeout=20)
        self.assertEqual(result.returncode, code, result.stderr.decode(errors='replace'))

    def reopen(self):
        return open_authority(self.root, self.identity)

    def recover(self, authorized):
        return DurableReferenceAuthority.recover_prepared(self.path, self.identity,
            SP, RP, witness=self.fixture.witness(self.root), authentication='test',
            authorize=lambda *_: authorized)

    def test_process_exit_before_witness_commit_keeps_original_state(self):
        original = self.fixture.read()
        self.kill_worker('before-cas', 71)
        self.assertEqual(self.fixture.read(), original)
        self.reopen().require_key('signer', SP)
        with self.assertRaises(RegistryRejected):
            self.recover(True)

    def test_process_exit_after_witness_commit_requires_forward_repair(self):
        original = self.fixture.read()
        self.kill_worker('after-cas', 72)
        current = self.fixture.read()
        self.assertNotEqual(current, original)
        with self.assertRaises(RegistryRejected):
            self.reopen()
        with self.assertRaises(RegistryRejected):
            self.recover(False)
        self.assertEqual(self.fixture.read(), current)
        repaired = self.recover(True)
        self.assertEqual(self.fixture.read(), current)
        for authority in (repaired, self.reopen()):
            authority.require_key('repository', RP)
            with self.assertRaises(RegistryRejected):
                authority.require_key('signer', SP)
        with self.assertRaises(RegistryRejected):
            self.recover(True)

    def test_cross_process_cas_has_one_winner(self):
        args = [sys.executable, __file__, '--worker', str(self.root),
                str(self.identity[0]), str(self.identity[1])]
        processes = []
        try:
            for suffix in ('x', 'y'):
                processes.append(subprocess.Popen(args + ['race-' + suffix],
                    stdout=subprocess.PIPE, stderr=subprocess.PIPE))
            codes = []
            for process in processes:
                _, err = process.communicate(timeout=20)
                self.assertIn(process.returncode, (0, 10), err.decode(errors='replace'))
                codes.append(process.returncode)
            self.assertEqual(sorted(codes), [0, 10])
            self.assertIn(self.reopen().read_seal(), (b'x' * 32, b'y' * 32))
        finally:
            for process in processes:
                if process.poll() is None:
                    process.kill()
                process.communicate()

    def test_disk_rollback_after_process_restart_is_rejected(self):
        original = self.path.read_bytes()
        self.kill_worker('after-commit', 73)
        current = self.fixture.read()
        self.path.write_bytes(original)
        self.assertEqual(self.fixture.read(), current)
        with self.assertRaises(RegistryRejected):
            self.reopen()
        repaired = self.recover(True)
        with self.assertRaises(RegistryRejected):
            repaired.require_key('signer', SP)
        self.assertEqual(self.fixture.read(), current)

    def reconstruct(self, authorize=None):
        return DurableReferenceAuthority.reconstruct_missing_candidate(
            self.path, self.root / 'authority' / 'reconstructed.db', SP, RP,
            witness=self.fixture.witness(self.root), authentication='test',
            authorize=authorize or (lambda auth, *_: auth == 'test'))

    def test_full_file_loss_after_crash_preserves_current_revocation(self):
        self.kill_worker('after-cas', 72)
        current = self.fixture.read()
        self.path.unlink()
        identity = self.reconstruct()
        target = self.root / 'authority' / 'reconstructed.db'
        self.assertFalse(self.path.exists())
        self.assertEqual(self.fixture.read(), current)
        recovered = DurableReferenceAuthority(target, identity, SP, RP,
            witness=self.fixture.witness(self.root))
        recovered.require_key('repository', RP)
        with self.assertRaises(RegistryRejected):
            recovered.require_key('signer', SP)
        with self.assertRaises(RegistryRejected):
            self.reconstruct()

    def test_full_file_loss_preserves_registry_seal_and_route(self):
        from migration_reference_cutover import ActiveRegistry
        authority = self.reopen()
        self.assertTrue(authority.advance_seal(None, b'z'*32))
        route = ActiveRegistry(str(self.root/'registry.db'), 1, 2, 1)
        self.assertTrue(authority.advance_route(None, route))
        current = self.fixture.read()
        self.path.unlink()
        identity = self.reconstruct()
        rebuilt = DurableReferenceAuthority(self.root/'authority'/'reconstructed.db',
            identity, SP, RP, witness=self.fixture.witness(self.root))
        self.assertEqual(rebuilt.read_seal(), b'z'*32)
        self.assertEqual(rebuilt.read_route(), route)
        self.assertEqual(self.fixture.read(), current)

    def test_full_loss_reconstruction_refuses_live_original_or_denied_permission(self):
        with self.assertRaises(RegistryRejected):
            self.reconstruct()
        self.path.unlink()
        with self.assertRaises(RegistryRejected):
            self.reconstruct(lambda *_: False)
        self.assertFalse((self.root/'authority'/'reconstructed.db').exists())

    def test_full_loss_reconstruction_refuses_tampered_prepared_row(self):
        self.kill_worker('after-cas', 72)
        self.path.unlink()
        journal = self.fixture.witness(self.root).recovery_journal
        record = journal._path(self.fixture.read())
        record.write_bytes(record.read_bytes().replace(b',1,0]', b',0,0]'))
        with self.assertRaises(RegistryRejected):
            self.reconstruct()
        self.assertFalse((self.root/'authority'/'reconstructed.db').exists())

    def test_full_loss_reconstruction_refuses_moving_witness(self):
        self.path.unlink()
        calls = 0
        def authorize(*_):
            nonlocal calls
            calls += 1
            if calls == 2:
                self.assertTrue(self.fixture.cas(self.fixture.read(), b'x'*32))
            return True
        with self.assertRaises(RegistryRejected):
            self.reconstruct(authorize)
        self.assertFalse((self.root/'authority'/'reconstructed.db').exists())

    def restore_prepared(self, authorize=lambda *_: True):
        return DurableReferenceAuthority.restore_missing_prepared(
            self.path, self.identity, SP, RP,
            witness=self.fixture.witness(self.root), authentication='test',
            authorize=authorize)

    def test_restore_missing_prepared_preserves_revocation_after_full_loss(self):
        self.kill_worker('after-commit', 73)
        expected = self.fixture.read()
        record = self.fixture.witness(self.root).recovery_journal._path(expected)
        record.unlink()
        self.assertEqual(self.restore_prepared(), expected)
        self.assertTrue(record.is_file())
        self.assertEqual(self.fixture.read(), expected)
        self.path.unlink()
        identity = self.reconstruct()
        rebuilt = DurableReferenceAuthority(self.root/'authority'/'reconstructed.db',
            identity, SP, RP, witness=self.fixture.witness(self.root))
        with self.assertRaises(RegistryRejected):
            rebuilt.require_key('signer', SP)

    def test_restore_missing_prepared_rejects_denial_or_existing_record(self):
        record = self.fixture.witness(self.root).recovery_journal._path(self.fixture.read())
        old = record.read_bytes()
        with self.assertRaises(RegistryRejected):
            self.restore_prepared()
        self.assertEqual(record.read_bytes(), old)
        record.unlink()
        with self.assertRaises(RegistryRejected):
            self.restore_prepared(lambda *_: False)
        self.assertFalse(record.exists())

    def test_restore_missing_prepared_rejects_stale_authority(self):
        self.kill_worker('after-cas', 72)
        record = self.fixture.witness(self.root).recovery_journal._path(self.fixture.read())
        record.unlink()
        with self.assertRaises(RegistryRejected):
            self.restore_prepared()
        self.assertFalse(record.exists())

    def test_restore_missing_prepared_rejects_moving_witness(self):
        record = self.fixture.witness(self.root).recovery_journal._path(self.fixture.read())
        record.unlink()
        def authorize(*_):
            self.assertTrue(self.fixture.cas(self.fixture.read(), b'x'*32))
            return True
        with self.assertRaises(RegistryRejected):
            self.restore_prepared(authorize)
        self.assertFalse(record.exists())

    def test_full_loss_reconstruction_rejects_existing_sidecars(self):
        self.path.unlink()
        target = self.root/'authority'/'reconstructed.db'
        for suffix in ('-journal', '-wal', '-shm'):
            with self.subTest(suffix=suffix):
                sidecar = Path(str(target)+suffix)
                sidecar.write_bytes(b'old sidecar')
                with self.assertRaises(RegistryRejected):
                    self.reconstruct()
                self.assertEqual(sidecar.read_bytes(), b'old sidecar')
                self.assertFalse(target.exists())
                sidecar.unlink()

    def test_full_loss_reconstruction_rejects_sidecar_appearing_during_authorization(self):
        self.path.unlink()
        target = self.root/'authority'/'reconstructed.db'
        calls = 0
        def authorize(*_):
            nonlocal calls
            calls += 1
            if calls == 2:
                Path(str(target)+'-wal').write_bytes(b'stale')
            return True
        with self.assertRaises(RegistryRejected):
            self.reconstruct(authorize)
        self.assertFalse(target.exists())

    def test_process_exit_after_local_commit_preserves_revocation(self):
        original = self.fixture.read()
        self.kill_worker('after-commit', 73)
        self.assertNotEqual(self.fixture.read(), original)
        with self.assertRaises(RegistryRejected):
            self.reopen().require_key('signer', SP)
        self.reopen().require_key('repository', RP)
        with self.assertRaises(RegistryRejected):
            self.recover(True)


if __name__ == '__main__':
    if len(sys.argv) == 6 and sys.argv[1] == '--worker':
        worker(Path(sys.argv[2]), (int(sys.argv[3]), int(sys.argv[4])), sys.argv[5])
    else:
        unittest.main()
