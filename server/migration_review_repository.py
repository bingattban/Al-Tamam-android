"""Offline authority-owned encrypted bundle store; no client upload endpoint.
Pins and AES key must originate outside this store and be provisioned independently.
A complete loss/rollback of the authority and its external pins is out of scope.
"""
import hashlib
import hmac
import os
import stat
import tempfile
from pathlib import Path
from cryptography.hazmat.primitives.ciphers.aead import AESGCM
from cryptography.exceptions import InvalidTag
from migration_reference_registry import Registry, RegistryRejected, require, ident, digest
from migration_review_bridge import JvmReviewBridge


def private_read(path, maximum):
    path = Registry._path(path)
    fd = os.open(path, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK)
    with os.fdopen(fd, 'rb') as stream:
        before = os.fstat(stream.fileno())
        require(stat.S_ISREG(before.st_mode) and before.st_uid == os.geteuid()
                and stat.S_IMODE(before.st_mode) == 0o600 and before.st_nlink == 1
                and 0 < before.st_size <= maximum)
        data = stream.read(maximum + 1)
        after = os.fstat(stream.fileno())
        def identity(s):
            return (s.st_dev,s.st_ino,s.st_mode,s.st_uid,s.st_nlink,s.st_size,s.st_mtime_ns,s.st_ctime_ns)
        require(len(data) == before.st_size and identity(before) == identity(after)
                and identity(after) == identity(path.lstat()))
        return data


def publish_new(path, data, *, validate=None):
    """Atomic no-clobber publication, including fsync of file and directory.
    A failure after publication never authorizes use; callers must revalidate.
    """
    path = Registry._path(path)
    require(not os.path.lexists(path))
    fd, tmp = tempfile.mkstemp(prefix='.review-', dir=path.parent)
    try:
        with os.fdopen(fd, 'wb') as stream:
            stream.write(data); stream.flush(); os.fsync(stream.fileno())
        if validate is not None: validate(Path(tmp))
        os.link(tmp, path, follow_symlinks=False)  # never replaces existing data
        os.unlink(tmp)
        directory = os.open(path.parent, os.O_DIRECTORY | os.O_RDONLY | os.O_NOFOLLOW)
        try: os.fsync(directory)
        finally: os.close(directory)
    finally:
        if os.path.lexists(tmp): os.unlink(tmp)


class ReviewBundleRepository:
    MAGIC = b'ATRE1'
    MAX = JvmReviewBridge.MAX_INPUT

    def __init__(self, directory, encryption_key, trusted_pins, *, key_guard=None):
        self._dir = Registry._path(Path(directory)/'probe').parent
        self._key = digest(encryption_key)
        require(key_guard is None or callable(key_guard))
        self._key_guard = key_guard
        self._check_key()
        self._cipher = AESGCM(self._key)
        # Freeze trusted configuration; no pin changes via load or provision.
        self._pins = {tuple(ident(v) for v in scope):digest(pin) for scope,pin in trusted_pins.items()}
        require(all(len(scope)==3 for scope in self._pins))

    def _check_key(self):
        if self._key_guard is not None:
            require(hmac.compare_digest(digest(self._key_guard()),self._key))

    def _scope(self, organization, lineage, actor):
        ids = tuple(map(ident,(organization,lineage,actor)))
        require(ids in self._pins)
        pin = self._pins[ids]
        scope = b''.join(ids)
        path = self._dir / ('-'.join(v.hex() for v in ids)+'.atr.enc')
        return path, scope, pin

    def _check(self, raw, scope, pin):
        require(type(raw) is bytes and 52 < len(raw) <= self.MAX and raw.startswith(b'ATR1'+scope)
                and hmac.compare_digest(hashlib.sha256(raw).digest(),pin))

    def provision(self, organization, lineage, actor, raw):
        """Explicit offline import; a pin must have been set independently first."""
        self._check_key()
        path, scope, pin = self._scope(organization,lineage,actor)
        self._check(raw,scope,pin)
        nonce = os.urandom(12)
        encrypted = self._cipher.encrypt(nonce,raw,self.MAGIC+scope+pin)
        publish_new(path,self.MAGIC+nonce+encrypted)
        require(self(organization,lineage,actor)==raw)

    def __call__(self, organization, lineage, actor):
        self._check_key()
        path, scope, pin = self._scope(organization,lineage,actor)
        raw = private_read(path,self.MAX+33)
        require(raw.startswith(self.MAGIC) and len(raw)>33)
        try: clear = self._cipher.decrypt(raw[5:17],raw[17:],self.MAGIC+scope+pin)
        except InvalidTag: raise RegistryRejected('bundle authentication failed') from None
        self._check(clear,scope,pin)
        return clear
