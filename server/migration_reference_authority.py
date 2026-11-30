"""Durable single-host authority adapter. Keep on independently administered storage.
File identity detects replacement, not in-place rollback of this authority itself.
No network, automatic provisioning, trust rotation, or production KMS.
"""
import hashlib
import json
import os
import sqlite3
import stat
from contextlib import contextmanager
from pathlib import Path
from migration_reference_registry import Registry, RegistryAnchor, require, digest
from migration_reference_cutover import ActiveRegistry


class AuthorityWitness:
    """Independent durable CAS contract. Backend must not share authority backup,
    credentials or rollback domain. None is *only* an unused provisioned slot.
    No production backend or automated repair is supplied.
    """
    def __init__(self, read, compare_and_swap, *, recovery_journal=None):
        require(callable(read) and callable(compare_and_swap))
        self.read, self.compare_and_swap = read, compare_and_swap
        require(recovery_journal is None or isinstance(recovery_journal, AuthorityRecoveryJournal))
        self.recovery_journal = recovery_journal

    def check(self, seal):
        require(self.read() == digest(seal))

    def advance(self, old, new, *, row=None):
        if self.recovery_journal is not None:
            self.recovery_journal.prepare(new, row)
        require(self.compare_and_swap(old, digest(new)) is True)
        self.check(new)


class AuthorityRecoveryJournal:
    """Private, immutable, seal-addressed prepared rows. Independent storage and
    maintenance access are required; this local adapter is not a remote witness.
    No secret keys or authentication tokens are recorded. Never deletes records.
    """
    MAX = 32768

    def __init__(self, directory):
        self.directory = Registry._path(Path(directory)/'probe').parent
        info = self.directory.stat()
        self.identity = info.st_dev, info.st_ino

    def _path(self, seal):
        path = Registry._path(self.directory/(digest(seal).hex()+'.prepared'))
        info = self.directory.stat()
        require((info.st_dev, info.st_ino) == self.identity)
        return path

    @staticmethod
    def _encode(row):
        require(type(row) is tuple and len(row)==9)
        return json.dumps([v.hex() if type(v) is bytes else v for v in row],
                          ensure_ascii=True, separators=(',', ':')).encode('ascii')

    def prepare(self, seal, row):
        from migration_review_repository import private_read, publish_new
        path = self._path(seal)
        raw = self._encode(row)
        require(len(raw) <= self.MAX)
        if not os.path.lexists(path):
            try: publish_new(path, raw)
            except FileExistsError: pass
        require(private_read(path, self.MAX) == raw)
        # An existing record may have survived an ambiguous publication.
        # Re-establish durability before allowing external CAS.
        fd = os.open(path.parent, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW)
        try: os.fsync(fd)
        finally: os.close(fd)

    def load(self, seal):
        from migration_review_repository import private_read
        raw = private_read(self._path(seal), self.MAX)
        try:
            values = json.loads(raw)
            require(type(values) is list and len(values)==9)
            for index in (0,1,2):
                if values[index] is not None:
                    values[index] = digest(bytes.fromhex(values[index]))
            row = tuple(values)
            require(self._encode(row) == raw)
            return row
        except (TypeError, ValueError, UnicodeError) as exc:
            from migration_reference_registry import RegistryRejected
            raise RegistryRejected('invalid prepared authority state') from exc


class DurableReferenceAuthority:
    _SELECT = 'SELECT signer,repository,seal,path,device,inode,generation,signer_revoked,repository_revoked FROM authority'

    _SCHEMA = '''CREATE TABLE authority(id INTEGER PRIMARY KEY CHECK(id=1),
                signer BLOB NOT NULL, repository BLOB NOT NULL, seal BLOB,
                path TEXT, device INTEGER, inode INTEGER, generation INTEGER,
                signer_revoked INTEGER NOT NULL CHECK(signer_revoked IN (0,1)),
                repository_revoked INTEGER NOT NULL CHECK(repository_revoked IN (0,1)))'''

    @staticmethod
    def _seal(db, row):
        schema = db.execute('SELECT type,name,tbl_name,sql FROM sqlite_master ORDER BY type,name').fetchall()
        encoded = json.dumps([db.execute('PRAGMA user_version').fetchone()[0], schema,
                              [v.hex() if type(v) is bytes else v for v in row]],
                             ensure_ascii=True, separators=(',', ':')).encode('ascii')
        return hashlib.sha256(b'AlTamam/authority-witness/v1\0' + encoded).digest()

    @staticmethod
    def _identity(path):
        s = path.lstat()
        require(stat.S_ISREG(s.st_mode) and s.st_uid == os.geteuid()
                and stat.S_IMODE(s.st_mode) == 0o600 and s.st_nlink == 1)
        return s.st_dev, s.st_ino

    @classmethod
    def provision(cls, path, signer_pin, repository_pin, *, witness=None):
        """Explicit one-time operation. Persist returned identity independently."""
        require(witness is None or isinstance(witness, AuthorityWitness))
        if witness is not None:
            require(witness.read() is None)
            if witness.recovery_journal is not None:
                require(witness.recovery_journal.directory != Path(path).parent)
        path = Registry._path(path)
        signer_pin, repository_pin = digest(signer_pin), digest(repository_pin)
        fd = os.open(path, os.O_CREAT | os.O_EXCL | os.O_NOFOLLOW | os.O_WRONLY, 0o600)
        os.close(fd)
        identity = cls._identity(path)
        db = sqlite3.connect(path.as_uri()+'?mode=rw', uri=True)
        try:
            db.execute('PRAGMA synchronous=FULL')
            db.execute('BEGIN IMMEDIATE')
            db.execute(cls._SCHEMA)
            db.execute('INSERT INTO authority VALUES(1,?,?,NULL,NULL,NULL,NULL,NULL,0,0)',
                       (signer_pin, repository_pin))
            db.execute('PRAGMA user_version='+('3' if witness is not None and witness.recovery_journal is not None else '2' if witness is not None else '1'))
            if witness is not None:
                row = db.execute(cls._SELECT).fetchone()
                witness.advance(None, cls._seal(db, row), row=row)
            db.commit()
        finally:
            db.close()
        fd = os.open(path.parent, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW)
        try: os.fsync(fd)
        finally: os.close(fd)
        return identity

    def __init__(self, path, identity, signer_pin, repository_pin, *, witness=None):
        require(witness is None or isinstance(witness, AuthorityWitness))
        self._witness = witness
        self.path = Registry._path(path)
        if witness is not None and witness.recovery_journal is not None:
            require(witness.recovery_journal.directory != self.path.parent)
        require(type(identity) is tuple and len(identity)==2 and
                all(type(v) is int and v>=0 for v in identity))
        self.identity = identity
        self.signer_pin, self.repository_pin = digest(signer_pin), digest(repository_pin)
        with self._transaction(): pass

    def _check_file(self):
        Registry._path(self.path)
        require(self._identity(self.path)==self.identity)

    @staticmethod
    def _route(row):
        fields = row[3:7]
        if fields == (None,)*4: return None
        path, device, inode, generation = fields
        require(type(path) is str and Path(path).is_absolute() and
                all(type(v) is int and v>=0 for v in (device,inode)) and
                type(generation) is int and generation>=1)
        return ActiveRegistry(*fields)

    @contextmanager
    def _transaction(self):
        self._check_file()
        db = sqlite3.connect(self.path.as_uri()+'?mode=rw', uri=True, timeout=5)
        try:
            db.execute('PRAGMA synchronous=FULL')
            db.execute('BEGIN IMMEDIATE')
            self._check_file()
            require(db.execute('PRAGMA user_version').fetchone()==(3 if self._witness is not None and self._witness.recovery_journal is not None else 2 if self._witness is not None else 1,))
            rows=db.execute(self._SELECT).fetchall()
            require(len(rows)==1)
            row=rows[0]
            require(row[:2]==(self.signer_pin,self.repository_pin) and
                    row[7] in (0,1) and row[8] in (0,1))
            if row[2] is not None: digest(row[2])
            route=self._route(row)
            require(route is None or row[2] is not None)
            before = None
            if self._witness is not None:
                before = self._seal(db, row)
                self._witness.check(before)
            yield db,row
            self._check_file()
            if self._witness is not None:
                after_rows = db.execute(self._SELECT).fetchall()
                require(len(after_rows) == 1)
                after = self._seal(db, after_rows[0])
                if after != before:
                    # External CAS first. If local commit fails afterwards, refuse
                    # all access on mismatch; never reset the witness automatically.
                    self._witness.advance(before, after, row=after_rows[0])
                else:
                    self._witness.check(before)
            db.commit()
        except BaseException:
            db.rollback()
            raise
        finally: db.close()

    @classmethod
    def recover_prepared(cls, path, identity, signer_pin, repository_pin, *,
                         witness, authentication, authorize):
        """Maintenance-only forward repair of an intact v3 authority file.

        All workers must be stopped by a trusted operator. Only the exact
        independently current witness seal can be restored. Never CAS the
        witness, create a new file, lower trust or activate a registry. Missing
        or corrupt files, missing prepared records and moving witnesses block.
        """
        require(isinstance(witness, AuthorityWitness) and
                witness.recovery_journal is not None and callable(authorize))
        path = Registry._path(path)
        require(witness.recovery_journal.directory != path.parent)
        require(type(identity) is tuple and len(identity)==2 and
                cls._identity(path)==identity)
        pins = digest(signer_pin), digest(repository_pin)
        expected = digest(witness.read())
        require(authorize(authentication, expected) is True)
        candidate = witness.recovery_journal.load(expected)
        require(candidate[:2]==pins and all(type(v) is int and v in (0,1) for v in candidate[7:]))
        if candidate[2] is not None: digest(candidate[2])
        require(cls._route(candidate) is None or candidate[2] is not None)
        db = sqlite3.connect(path.as_uri()+'?mode=rw', uri=True, timeout=5)
        try:
            db.execute('PRAGMA trusted_schema=OFF')
            db.execute('PRAGMA synchronous=FULL')
            db.execute('BEGIN IMMEDIATE')
            require(cls._identity(path)==identity)
            require(db.execute('PRAGMA user_version').fetchone()==(3,))
            require(db.execute('PRAGMA integrity_check').fetchall()==[('ok',)])
            rows = db.execute(cls._SELECT).fetchall()
            require(len(rows)==1 and rows[0][:2]==pins)
            require(cls._seal(db, candidate)==expected)
            require(cls._seal(db, rows[0])!=expected)
            # No permission based on client-supplied identity or stale ticket.
            require(authorize(authentication, expected) is True)
            require(witness.read()==expected)
            db.execute('UPDATE authority SET signer=?,repository=?,seal=?,path=?,device=?,inode=?,generation=?,signer_revoked=?,repository_revoked=? WHERE id=1', candidate)
            require(db.execute(cls._SELECT).fetchall()==[candidate])
            require(cls._seal(db,candidate)==expected and cls._identity(path)==identity)
            witness.check(expected)
            db.commit()
        except BaseException:
            db.rollback()
            raise
        finally:
            db.close()
        # A changed witness after commit still blocks all guarded access.
        witness.check(expected)
        return cls(path,identity,*pins,witness=witness)

    @classmethod
    def restore_missing_prepared(cls, path, identity, signer_pin, repository_pin, *,
                                 witness, authentication, authorize):
        """Maintenance-only repair of a missing prepared row from an intact
        authority that matches the independently current witness exactly.

        Never overwrites an existing record or changes the witness. Workers
        must be fenced by the operator; a moving witness blocks acceptance.
        """
        require(isinstance(witness, AuthorityWitness) and
                witness.recovery_journal is not None and callable(authorize))
        authority = cls(path, identity, signer_pin, repository_pin, witness=witness)
        journal = witness.recovery_journal
        with authority._transaction() as (db, row):
            db.execute('PRAGMA trusted_schema=OFF')
            require(db.execute('PRAGMA integrity_check').fetchall()==[('ok',)])
            expected = cls._seal(db, row)
            witness.check(expected)
            require(not os.path.lexists(journal._path(expected)))
            require(authorize(authentication, expected, authority.path) is True)
            authority._check_file()
            witness.check(expected)
            journal.prepare(expected, row)
            require(journal.load(expected)==row)
            witness.check(expected)
        # If the witness moves after the write, the immutable record is merely
        # historical; it cannot authorize recovery of the new state.
        witness.check(expected)
        return expected

    @staticmethod
    def _require_clean_candidate(path):
        # SQLite can consume sidecars on its first open. A supposedly fresh
        # destination must not inherit a previous database's recovery state.
        require(not any(os.path.lexists(str(path)+suffix)
                        for suffix in ('-journal', '-wal', '-shm')))

    @classmethod
    def reconstruct_missing_candidate(cls, lost_path, target, signer_pin, repository_pin, *,
                                      witness, authentication, authorize):
        """Maintenance-only reconstruction of a *candidate*, not a cutover.

        Requires an independently current v3 witness and its exact prepared row.
        The operator must stop and fence all workers and attest permanent loss of
        the original file; this method cannot verify fencing or a remote backup.
        Never replaces a file, advances the witness or changes the active registry.
        Returns the new file identity for separate, explicit administrative review.
        An ambiguous publication or a moving witness must not be treated as success.
        """
        import tempfile
        from migration_review_repository import private_read, publish_new
        require(isinstance(witness, AuthorityWitness) and
                witness.recovery_journal is not None and callable(authorize))
        lost_path, target = Registry._path(lost_path), Registry._path(target)
        require(lost_path != target and
                witness.recovery_journal.directory not in (lost_path.parent, target.parent) and
                not os.path.lexists(lost_path) and not os.path.lexists(target))
        cls._require_clean_candidate(target)
        pins = digest(signer_pin), digest(repository_pin)
        expected = digest(witness.read())
        def check_permission():
            require(not os.path.lexists(lost_path) and
                    authorize(authentication, expected, lost_path, target) is True)
            witness.check(expected)
            cls._require_clean_candidate(target)
        check_permission()
        row = witness.recovery_journal.load(expected)
        require(row[:2] == pins and all(type(v) is int and v in (0,1) for v in row[7:]))
        if row[2] is not None: digest(row[2])
        require(cls._route(row) is None or row[2] is not None)
        # Construct privately; do not publish any candidate until its schema and
        # complete row have been independently matched against the witness.
        with tempfile.TemporaryDirectory(prefix='.authority-reconstruct-', dir=target.parent) as directory:
            scratch = Path(directory) / 'state.db'
            fd = os.open(scratch, os.O_CREAT | os.O_EXCL | os.O_NOFOLLOW | os.O_WRONLY, 0o600)
            os.close(fd)
            db = sqlite3.connect(scratch.as_uri()+'?mode=rw', uri=True)
            try:
                db.execute('PRAGMA trusted_schema=OFF')
                db.execute('PRAGMA synchronous=FULL')
                db.execute('BEGIN IMMEDIATE')
                db.execute(cls._SCHEMA)
                db.execute('PRAGMA user_version=3')
                db.execute('INSERT INTO authority VALUES(1,?,?,?,?,?,?,?,?,?)', row)
                require(db.execute(cls._SELECT).fetchall()==[row] and cls._seal(db,row)==expected)
                require(db.execute('PRAGMA integrity_check').fetchall()==[('ok',)])
                db.commit()
            finally:
                db.close()
            raw = private_read(scratch, 1024*1024)
            check_permission()
            publish_new(target, raw)
            identity = cls._identity(target)
            cls._require_clean_candidate(target)
            require(private_read(target, 1024*1024)==raw)
            # Verify the final published bytes through the same guarded open.
            cls(target, identity, *pins, witness=witness)
            require(not os.path.lexists(lost_path))
            witness.check(expected)
            return identity

    def read_seal(self):
        with self._transaction() as (_,row): return row[2]

    def advance_seal(self, old, new):
        if old is not None: digest(old)
        digest(new)
        with self._transaction() as (db,row):
            if row[2]!=old: return False
            db.execute('UPDATE authority SET seal=? WHERE id=1',(new,))
            return True

    def anchor(self):
        return RegistryAnchor(self.signer_pin,self.read_seal,self.advance_seal)

    def read_route(self):
        with self._transaction() as (_,row): return self._route(row)

    def advance_route(self, old, new):
        require(type(new) is ActiveRegistry and (old is None or type(old) is ActiveRegistry))
        require(type(new.generation) is int and new.generation==(1 if old is None else old.generation+1))
        require(Path(new.path).is_absolute() and all(type(v) is int and v>=0 for v in (new.device,new.inode)))
        with self._transaction() as (db,row):
            if self._route(row)!=old: return False
            require(row[2] is not None)
            db.execute('UPDATE authority SET path=?,device=?,inode=?,generation=? WHERE id=1',
                       (new.path,new.device,new.inode,new.generation))
            return True

    def cutover(self, directory, lock_identity, authorize, authorize_cutover):
        from migration_reference_cutover import RegistryCutover
        require(Path(directory).resolve()!=self.path.parent)
        return RegistryCutover(directory,self.anchor(),self.read_route,self.advance_route,
                               lock_identity,authorize,authorize_cutover)

    def require_key(self, purpose, pin):
        require(purpose in ('signer','repository'))
        with self._transaction() as (_,row):
            index=0 if purpose=='signer' else 1
            require(digest(pin)==row[index] and row[7+index]==0)

    def revoke_key(self, purpose, pin, authentication, authorize):
        """Permanent revocation; authorize is trusted host policy, not client input."""
        require(purpose in ('signer','repository') and callable(authorize))
        pin=digest(pin)
        require(authorize(authentication,purpose,pin) is True)
        with self._transaction() as (db,row):
            index=0 if purpose=='signer' else 1
            require(pin==row[index] and row[7+index]==0)
            column='signer_revoked' if index==0 else 'repository_revoked'
            db.execute('UPDATE authority SET '+column+'=1 WHERE id=1')
