"""Offline single-host managed registry routing. No HTTP or production backend.
All managed workers must share the same private lock and independent route CAS.
Legacy unguarded Registry is not an enforcement boundary; do not deploy it.
"""
import fcntl
import os
import stat
from contextlib import contextmanager
from dataclasses import dataclass
from pathlib import Path
from migration_reference_registry import Registry, RegistryAnchor, require
from migration_reference_recovery import RegistryRecoveryReview


@dataclass(frozen=True)
class ActiveRegistry:
    path: str
    device: int
    inode: int
    generation: int


class RegistryCutover:
    def __init__(self, directory, anchor, route_read, route_cas, lock_identity,
                 authorize, authorize_cutover):
        self._directory = Registry._path(Path(directory)/'probe').parent
        self._lock = self._directory/'registry-route.lock'
        require(isinstance(anchor, RegistryAnchor) and all(callable(v) for v in
                (route_read,route_cas,authorize,authorize_cutover)))
        require(type(lock_identity) is tuple and len(lock_identity)==2 and
                all(type(v) is int and v>=0 for v in lock_identity))
        self._lock_identity = lock_identity
        self._anchor, self._read, self._cas = anchor, route_read, route_cas
        self._review = RegistryRecoveryReview(anchor,authorize)
        self._authorize = authorize_cutover

    @staticmethod
    def provision_lock(directory):
        """Explicit offline operation. Store returned identity independently."""
        path = Registry._path(Path(directory)/'registry-route.lock')
        fd = os.open(path,os.O_CREAT|os.O_EXCL|os.O_NOFOLLOW|os.O_WRONLY,0o600)
        try:
            os.fsync(fd); s=os.fstat(fd)
        finally: os.close(fd)
        fd=os.open(path.parent,os.O_DIRECTORY|os.O_RDONLY|os.O_NOFOLLOW)
        try: os.fsync(fd)
        finally: os.close(fd)
        return s.st_dev,s.st_ino

    @contextmanager
    def _exclusive(self):
        Registry._path(self._lock)
        fd=os.open(self._lock,os.O_RDONLY|os.O_NOFOLLOW|os.O_NONBLOCK)
        try:
            s=os.fstat(fd)
            require(stat.S_ISREG(s.st_mode) and s.st_uid==os.geteuid() and
                    stat.S_IMODE(s.st_mode)==0o600 and s.st_nlink==1 and
                    (s.st_dev,s.st_ino)==self._lock_identity)
            # Refuse rather than wait indefinitely behind a stuck worker.
            fcntl.flock(fd,fcntl.LOCK_EX|fcntl.LOCK_NB)
            t=self._lock.lstat()
            require((t.st_dev,t.st_ino)==self._lock_identity)
            yield
            t=self._lock.lstat()
            require((t.st_dev,t.st_ino)==self._lock_identity)
        finally: os.close(fd)

    def _record(self,path,generation):
        p=Registry._path(path)
        require(p.parent==self._directory and p!=self._lock and
                type(generation) is int and generation>=1)
        s=p.lstat()
        require(stat.S_ISREG(s.st_mode) and s.st_uid==os.geteuid() and
                stat.S_IMODE(s.st_mode)==0o600 and s.st_nlink==1)
        return ActiveRegistry(str(p),s.st_dev,s.st_ino,generation)

    def _current(self):
        route=self._read()
        require(type(route) is ActiveRegistry and self._record(route.path,route.generation)==route)
        return route

    @contextmanager
    def _guard(self,path,expected_route):
        with self._exclusive():
            route=self._current()
            require(str(path)==route.path and route==expected_route)
            yield
            require(self._current()==route)

    def open_active(self):
        route=self._current()
        return Registry(route.path,anchor=self._anchor,transaction_guard=lambda path:self._guard(path,route))

    def establish(self,path,organization,lineage,commitment,authentication):
        """Only explicit first routing, never on startup. Existing anchor required."""
        with self._exclusive():
            require(self._read() is None)
            return self._activate(None,path,1,organization,lineage,commitment,authentication)

    def cutover(self,staged_path,organization,lineage,commitment,authentication):
        with self._exclusive():
            # The old file may be lost. Its independently stored route must still exist.
            old=self._read()
            require(type(old) is ActiveRegistry and old.path!=str(staged_path) and
                    type(old.generation) is int and old.generation>=1)
            return self._activate(old,staged_path,old.generation+1,organization,lineage,commitment,authentication)

    def _activate(self,old,path,generation,organization,lineage,commitment,authentication):
        new=self._record(path,generation)
        if old is not None:
            require((new.device,new.inode)!=(old.device,old.inode))
        result=self._review.assess(path,organization,lineage,commitment,authentication)
        require(self._authorize(authentication,old,new,result.anchor_seal) is True)
        require(self._review.assess(path,organization,lineage,commitment,authentication)==result)
        require(self._record(path,generation)==new and self._anchor.read()==result.anchor_seal
                and self._read()==old)
        require(self._cas(old,new) is True)
        # If CAS outcome is ambiguous, never roll it back; inspect independently.
        require(self._current()==new and self._anchor.read()==result.anchor_seal)
        return new
