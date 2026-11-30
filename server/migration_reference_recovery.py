"""Read-only administrative recovery assessment, never repairs a registry or anchor.
Only a candidate matching the independently current anchor may be considered for
an offline restore. A missing anchor or lack of matching backup stays blocked.
"""
import os
import sqlite3
import stat
from contextlib import closing
from dataclasses import dataclass
from migration_reference_registry import Registry, RegistryAnchor, require, ident, digest


@dataclass(frozen=True)
class RecoveryAssessment:
    state: str
    anchor_seal: bytes
    # This is a point-in-time assessment, not permission to restore or write.
    ready_for_write: bool = False


class RegistryRecoveryReview:
    def __init__(self, anchor, authorize):
        require(isinstance(anchor, RegistryAnchor) and callable(authorize))
        self._anchor, self._authorize = anchor, authorize

    def assess(self, candidate_path, organization, lineage, commitment, authentication):
        org, src = ident(organization), ident(lineage)
        commitment = digest(commitment)
        actor = ident(self._authorize(authentication, organization, lineage))
        expected = digest(self._anchor.read())
        p = Registry._path(candidate_path)
        info = p.lstat()
        require(stat.S_ISREG(info.st_mode) and info.st_uid == os.geteuid()
                and stat.S_IMODE(info.st_mode) == 0o600 and info.st_nlink == 1)
        # Only a closed standalone copy; never replay untrusted SQLite journals.
        require(not any(os.path.lexists(str(p)+suffix) for suffix in ('-wal','-shm','-journal')))
        with closing(sqlite3.connect(p.as_uri()+'?mode=ro&immutable=1', uri=True)) as db:
            db.execute('PRAGMA trusted_schema=OFF')
            db.execute('PRAGMA query_only=ON')
            require(db.execute('PRAGMA user_version').fetchone() == (Registry.ANCHORED_VERSION,))
            require(db.execute('PRAGMA integrity_check').fetchall() == [('ok',)])
            require(not db.execute('PRAGMA foreign_key_check').fetchall())
            require(self._anchor.seal(db) == expected)
            row = Registry._scope(db,org,src)
            require(row is not None and row[:2] == (commitment,actor))
            require(row[2] in ('RESERVED','APPROVED','REVOKED'))
        after = p.lstat()
        def identity(st):
            return (st.st_dev, st.st_ino, st.st_mode, st.st_uid, st.st_nlink,
                    st.st_size, st.st_mtime_ns, st.st_ctime_ns)
        require(identity(after) == identity(info) and self._anchor.read() == expected)
        return RecoveryAssessment(row[2],expected)


@dataclass(frozen=True)
class StagedRecovery:
    path: str
    state: str
    anchor_seal: bytes
    ready_for_write: bool = False


class RegistryRecoveryStager:
    """Explicit offline restore to a NEW path, never a live registry replacement.
    Requires independently authorized operator and current anchor. Service cutover
    remains a separate maintenance action; do not activate this result blindly.
    """
    MAX_DATABASE = 128 * 1024 * 1024

    def __init__(self, anchor, authorize, authorize_restore):
        require(callable(authorize_restore))
        self._review = RegistryRecoveryReview(anchor,authorize)
        self._anchor = anchor
        self._authorize_restore = authorize_restore

    def stage(self, candidate, destination, organization, lineage, commitment, authentication):
        from migration_review_repository import private_read, publish_new
        source = Registry._path(candidate)
        target = Registry._path(destination)
        require(source != target and not os.path.lexists(target))
        require(not any(os.path.lexists(str(target)+suffix) for suffix in ('-wal','-shm','-journal')))
        args = (organization,lineage,commitment,authentication)
        assessment = self._review.assess(source,*args)
        # The database contains ALL scopes, not just the reviewed organization.
        require(self._authorize_restore(authentication, assessment.anchor_seal) is True)
        raw = private_read(source,self.MAX_DATABASE)
        def validate(path):
            require(self._review.assess(path,*args) == assessment)
            require(self._anchor.read() == assessment.anchor_seal)
            require(self._authorize_restore(authentication, assessment.anchor_seal) is True)
        publish_new(target,raw,validate=validate)
        # If this fails, the staged file stays unactivated for investigation.
        validate(target)
        return StagedRecovery(str(target),assessment.state,assessment.anchor_seal)
