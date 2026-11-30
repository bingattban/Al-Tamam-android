"""Local prototype of independent migration authority state, not an HTTP service.
Run only in an independently controlled private directory. The operator supplies
an independently verified root UUID; this module does NOT authenticate it or sign
attestations. No automatic initialization, recovery mutation or production access.
SQLite durability is not protection against rollback of the authority host itself.
"""
import os
import hashlib
import struct
import sqlite3
import stat
import time
import uuid
from contextlib import closing, contextmanager, nullcontext
from pathlib import Path


class RegistryRejected(ValueError):
    pass


def require(condition):
    if not condition:
        raise RegistryRejected('migration reference rejected')


def ident(value):
    require(isinstance(value, uuid.UUID) and value.int != 0)
    return value.bytes


def digest(value):
    require(type(value) is bytes and len(value) == 32)
    return value


class RegistryAnchor:
    """External atomic compare-and-swap contract. Backend must be independently
    controlled, durable and rollback resistant; never store it alongside SQLite.
    No production backend is supplied. None means never provisioned, not missing
    or unavailable; backend failures must raise. An ambiguous advance blocks use.
    """
    def __init__(self, key_fingerprint, read, compare_and_swap):
        self.key_fingerprint = digest(key_fingerprint)
        require(callable(read) and callable(compare_and_swap))
        self.read, self.compare_and_swap = read, compare_and_swap

    def seal(self, db):
        d = hashlib.sha256(b'AlTamam/reference-registry-anchor/v1\0' + self.key_fingerprint)
        # Explicit stable table/column ordering and unambiguous typed fields.
        for query in (
            'PRAGMA user_version',
            'SELECT type,name,tbl_name,sql FROM sqlite_master ORDER BY type,name',
            'SELECT org,lineage,commitment,root,state FROM scopes ORDER BY org,lineage',
            'SELECT id,org,lineage,commitment,actor,reason,issued,used FROM tickets ORDER BY id',
            'SELECT seq,org,lineage,action,ticket,happened FROM events ORDER BY seq',
        ):
            d.update(b'T')
            for row in db.execute(query):
                d.update(b'R')
                for value in row:
                    if value is None: d.update(b'N'); continue
                    if type(value) is bytes: tag, raw = b'B', value
                    elif type(value) is str: tag, raw = b'S', value.encode('utf-8')
                    elif type(value) is int: tag, raw = b'I', struct.pack('>q', value)
                    else: raise RegistryRejected('invalid anchored value')
                    d.update(tag + struct.pack('>Q', len(raw)) + raw)
            d.update(b'E')
        return d.digest()


class Registry:
    VERSION = 1
    ANCHORED_VERSION = 2
    TTL = 60

    @staticmethod
    def _path(path):
        p = Path(path)
        require(p.is_absolute() and p.parent.resolve() == p.parent)
        info = p.parent.stat()
        require(info.st_uid == os.geteuid() and stat.S_IMODE(info.st_mode) == 0o700)
        return p

    @classmethod
    def initialize(cls, path, *, anchor=None):
        """Explicit one-time provisioning only; never call on missing startup data."""
        require(anchor is None or isinstance(anchor, RegistryAnchor))
        if anchor is not None: require(anchor.read() is None)
        p = cls._path(path)
        fd = os.open(p, os.O_CREAT | os.O_EXCL | os.O_NOFOLLOW | os.O_WRONLY, 0o600)
        os.close(fd)
        with closing(sqlite3.connect(p)) as db:
            db.execute('PRAGMA synchronous=FULL')
            db.executescript(f'''
              BEGIN IMMEDIATE;
              CREATE TABLE scopes(org BLOB NOT NULL, lineage BLOB NOT NULL,
                commitment BLOB NOT NULL, root BLOB NOT NULL,
                state TEXT NOT NULL CHECK(state IN ('RESERVED','APPROVED','REVOKED')),
                PRIMARY KEY(org,lineage));
              CREATE TABLE tickets(id BLOB PRIMARY KEY NOT NULL, org BLOB NOT NULL,
                lineage BLOB NOT NULL, commitment BLOB NOT NULL, actor BLOB NOT NULL,
                reason BLOB NOT NULL, issued INTEGER NOT NULL, used INTEGER,
                FOREIGN KEY(org,lineage) REFERENCES scopes(org,lineage));
              CREATE TABLE events(seq INTEGER PRIMARY KEY, org BLOB NOT NULL,
                lineage BLOB NOT NULL, action TEXT NOT NULL, ticket BLOB,
                happened INTEGER NOT NULL);
              PRAGMA user_version={cls.ANCHORED_VERSION if anchor is not None else cls.VERSION};
              COMMIT;
            ''')
        fd = os.open(p.parent, os.O_DIRECTORY | os.O_RDONLY)
        try:
            os.fsync(fd)
        finally:
            os.close(fd)
        if anchor is not None:
            require(isinstance(anchor, RegistryAnchor))
            # Only explicit fresh provisioning can create an external anchor.
            with closing(sqlite3.connect(p.as_uri() + '?mode=rw', uri=True)) as db:
                db.execute('BEGIN IMMEDIATE')
                require(anchor.read() is None)
                require(anchor.compare_and_swap(None, anchor.seal(db)) is True)
                db.commit()
        return cls(p, anchor=anchor)

    def __init__(self, path, *, anchor=None, transaction_guard=None):
        require(anchor is None or isinstance(anchor, RegistryAnchor))
        require(transaction_guard is None or (anchor is not None and callable(transaction_guard)))
        self._transaction_guard = transaction_guard
        self.anchor = anchor
        self.path = self._path(path)
        with self._transaction():
            pass

    @contextmanager
    def _transaction(self):
        guard = self._transaction_guard
        with guard(self.path) if guard is not None else nullcontext():
            with self._database_transaction() as db:
                yield db

    @contextmanager
    def _database_transaction(self):
        self._path(self.path)
        info = self.path.lstat()
        require(stat.S_ISREG(info.st_mode) and info.st_uid == os.geteuid()
                and stat.S_IMODE(info.st_mode) == 0o600 and info.st_nlink == 1)
        db = sqlite3.connect(self.path.as_uri() + '?mode=rw', uri=True, timeout=5)
        try:
            db.execute('PRAGMA foreign_keys=ON')
            db.execute('PRAGMA synchronous=FULL')
            db.execute('BEGIN IMMEDIATE')
            version = self.ANCHORED_VERSION if self.anchor is not None else self.VERSION
            require(db.execute('PRAGMA user_version').fetchone() == (version,))
            require({r[0] for r in db.execute("SELECT name FROM sqlite_master WHERE type='table'")} == {'scopes','tickets','events'})
            before = None
            if self.anchor is not None:
                before = self.anchor.seal(db)
                require(self.anchor.read() == before)
            yield db
            if self.anchor is not None:
                after = self.anchor.seal(db)
                if after != before:
                    # Advance outside SQLite BEFORE commit. Crash/ambiguous CAS or
                    # commit failure can lock the registry, never release stale proof.
                    require(self.anchor.compare_and_swap(before, after) is True)
                else:
                    require(self.anchor.read() == before)
            db.commit()
        except BaseException:
            db.rollback()
            raise
        finally:
            db.close()

    @staticmethod
    def _scope(db, org, lineage):
        return db.execute('SELECT commitment,root,state FROM scopes WHERE org=? AND lineage=?', (org,lineage)).fetchone()

    @staticmethod
    def _event(db, org, lineage, action, ticket=None):
        db.execute('INSERT INTO events(org,lineage,action,ticket,happened) VALUES(?,?,?,?,?)',
                   (org,lineage,action,ticket,int(time.time())))

    def reserve(self, organization, source_lineage, commitment, verified_root):
        """Trusted operator only. No implicit reservation on a state lookup."""
        org, lineage, root = map(ident, (organization,source_lineage,verified_root))
        commitment = digest(commitment)
        with self._transaction() as db:
            require(self._scope(db,org,lineage) is None)
            db.execute("INSERT INTO scopes VALUES(?,?,?,?,'RESERVED')", (org,lineage,commitment,root))
            self._event(db,org,lineage,'RESERVED')

    def transition(self, organization, source_lineage, commitment, verified_root, target):
        org,lineage,root = map(ident,(organization,source_lineage,verified_root))
        commitment = digest(commitment)
        with self._transaction() as db:
            row = self._scope(db,org,lineage)
            require(row is not None and row[:2] == (commitment,root))
            require((row[2],target) in {('RESERVED','APPROVED'),('RESERVED','REVOKED'),('APPROVED','REVOKED')})
            db.execute('UPDATE scopes SET state=? WHERE org=? AND lineage=?',(target,org,lineage))
            self._event(db,org,lineage,target)

    def state(self, organization, source_lineage, commitment):
        org,lineage = map(ident,(organization,source_lineage))
        commitment = digest(commitment)
        with self._transaction() as db:
            row = self._scope(db,org,lineage)
            return row[2] if row is not None and row[0] == commitment else 'CONFLICT'

    def issue_review_ticket(self, organization, source_lineage, commitment, verified_root, reason_digest):
        org,lineage,root = map(ident,(organization,source_lineage,verified_root))
        commitment,reason = digest(commitment),digest(reason_digest)
        ticket = uuid.uuid4()
        with self._transaction() as db:
            require(self._scope(db,org,lineage) == (commitment,root,'APPROVED'))
            db.execute('INSERT INTO tickets VALUES(?,?,?,?,?,?,?,NULL)',
                       (ticket.bytes,org,lineage,commitment,root,reason,int(time.time())))
            self._event(db,org,lineage,'TICKET_ISSUED',ticket.bytes)
        return ticket

    def consume_review_ticket(self, organization, source_lineage, commitment, verified_root, ticket, reason_digest):
        """Commit single-use evidence before returning; not a signed attestation or recovery permit."""
        org,lineage,root,tid = map(ident,(organization,source_lineage,verified_root,ticket))
        commitment,reason = digest(commitment),digest(reason_digest)
        with self._transaction() as db:
            require(self._scope(db,org,lineage) == (commitment,root,'APPROVED'))
            row = db.execute('SELECT org,lineage,commitment,actor,reason,issued,used FROM tickets WHERE id=?',(tid,)).fetchone()
            now = int(time.time())
            require(row is not None and row[:5] == (org,lineage,commitment,root,reason)
                    and row[6] is None and 0 <= now-row[5] <= self.TTL)
            require(db.execute('UPDATE tickets SET used=? WHERE id=? AND used IS NULL',(now,tid)).rowcount == 1)
            self._event(db,org,lineage,'TICKET_CONSUMED',tid)
