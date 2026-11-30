"""Durable single-host revocation state for a dedicated Linux service.
Provision explicitly in a private, trusted local directory. Never recreate a
missing journal at startup. An exclusive lifetime lease prevents simultaneous
service instances using the same file. This is not a distributed revocation
store or protection against privileged rollback of the filesystem.
"""
import fcntl
import os
import re
import stat
import secrets
from pathlib import Path

from jwt_verifier import TokenRejected, require

MAX_KIDS = 128
MAX_BYTES = 32768


def valid_kid(kid):
    require(type(kid) is str and re.fullmatch(r'[A-Za-z0-9._-]{1,128}', kid))


def header(issuer):
    require(type(issuer) is str and re.fullmatch(r'https://[A-Za-z0-9.-]+/auth/v1', issuer))
    return ('ALTAMAM-REVOKED-1 ' + issuer + '\n').encode('ascii')


def open_parent(path):
    path = Path(path)
    require(path.is_absolute() and path.name not in ('', '.', '..'))
    fd = os.open(path.parent, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW | os.O_CLOEXEC)
    try:
        info = os.fstat(fd)
        require(info.st_uid == os.geteuid() and stat.S_IMODE(info.st_mode) == 0o700)
        return fd, path.name
    except BaseException:
        os.close(fd)
        raise


def write_all(fd, data):
    while data:
        written = os.write(fd, data)
        require(written > 0)
        data = data[written:]


class RevocationJournal:
    @staticmethod
    def initialize(path, issuer, revoked_kids=()):
        """One-time operator action, never an automatic startup fallback."""
        directory = fd = None
        staging = None
        try:
            require(type(revoked_kids) is tuple and len(revoked_kids) <= MAX_KIDS)
            for kid in revoked_kids:
                valid_kid(kid)
            require(len(set(revoked_kids)) == len(revoked_kids))
            data = header(issuer) + b''.join((kid + '\n').encode('ascii') for kid in revoked_kids)
            directory, name = open_parent(path)
            staging = ".revocation-init-" + secrets.token_hex(16)
            fd = os.open(staging, os.O_WRONLY | os.O_CREAT | os.O_EXCL | os.O_NOFOLLOW | os.O_CLOEXEC,
                         0o600, dir_fd=directory)
            fcntl.flock(fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
            os.fchmod(fd, 0o600)
            write_all(fd, data)
            os.fsync(fd)
            os.link(staging, name, src_dir_fd=directory, dst_dir_fd=directory, follow_symlinks=False)
            os.unlink(staging, dir_fd=directory)
            staging = None
            os.fsync(directory)
        except Exception:
            raise TokenRejected('token not authorized') from None
        finally:
            if staging is not None and directory is not None and fd is not None:
                try:
                    os.unlink(staging, dir_fd=directory)
                except OSError:
                    pass
            if fd is not None:
                os.close(fd)
            if directory is not None:
                os.close(directory)

    def __init__(self, path, issuer):
        self._fd = None
        directory = fd = None
        try:
            prefix = header(issuer)
            directory, name = open_parent(path)
            fd = os.open(name, os.O_RDWR | os.O_APPEND | os.O_NOFOLLOW | os.O_CLOEXEC | os.O_NONBLOCK,
                         dir_fd=directory)
            info = os.fstat(fd)
            require(stat.S_ISREG(info.st_mode) and info.st_uid == os.geteuid() and
                    stat.S_IMODE(info.st_mode) == 0o600 and info.st_nlink == 1)
            fcntl.flock(fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
            require(0 < os.fstat(fd).st_size <= MAX_BYTES)
            data = bytearray()
            while len(data) <= MAX_BYTES:
                chunk = os.read(fd, min(4096, MAX_BYTES + 1 - len(data)))
                if not chunk:
                    break
                data.extend(chunk)
            require(len(data) <= MAX_BYTES and data.startswith(prefix) and data.endswith(b'\n'))
            entries = data[len(prefix):].decode('ascii').splitlines()
            require(len(entries) <= MAX_KIDS and len(set(entries)) == len(entries))
            for kid in entries:
                valid_kid(kid)
            # Reject CRLF, embedded control characters, or other noncanonical data.
            require(bytes(data) == prefix + b''.join((kid + '\n').encode('ascii') for kid in entries))
            os.fsync(fd)
            os.fsync(directory)
            self._kids = set(entries)
            self._fd, fd = fd, None
        except Exception:
            raise TokenRejected('token not authorized') from None
        finally:
            if fd is not None:
                os.close(fd)
            if directory is not None:
                os.close(directory)

    @property
    def revoked(self):
        require(self._fd is not None)
        return tuple(sorted(self._kids))

    def append(self, kid):
        """Serialize through FenceService. Acknowledge only after fsync."""
        try:
            require(self._fd is not None)
            valid_kid(kid)
            if kid in self._kids:
                return
            require(len(self._kids) < MAX_KIDS)
            write_all(self._fd, (kid + '\n').encode('ascii'))
            os.fsync(self._fd)
            self._kids.add(kid)
        except Exception:
            raise TokenRejected('token not authorized') from None

    def close(self):
        fd, self._fd = self._fd, None
        if fd is not None:
            os.close(fd)
