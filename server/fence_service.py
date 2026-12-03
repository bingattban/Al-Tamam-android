"""Server-side composition only; no HTTP listener, scheduler or deployment.
Construct from trusted startup settings and a private DB connection factory.
Only the body and bearer token enter the request path. Key refresh and emergency
revocation are administrative control-plane operations, never request routes.
An explicitly provisioned private journal is mandatory on this single-host
service. The host must enforce outer deadlines and coordinate failed revocations
and backups. SQL remains authoritative for live account, session, role and scope.
"""
import threading

from fence_gateway import GatewayRejected, settle
from jwks_https import HttpsJwksSource
from jwt_verifier import RotatingJwtVerifier, require
from revocation_journal import RevocationJournal, valid_kid


DEFAULT_MAX_INFLIGHT = 4
MAX_INFLIGHT_LIMIT = 16


class FenceService:
    def __init__(self, issuer, *, connect, revocation_path, ttl_seconds=120, timeout_seconds=8,
                 max_inflight=DEFAULT_MAX_INFLIGHT, restricted_execution=False):
        require(callable(connect))
        require(type(restricted_execution) is bool)
        self._restricted_execution = restricted_execution
        require(type(max_inflight) is int and 1 <= max_inflight <= MAX_INFLIGHT_LIMIT)
        self._admissions = threading.BoundedSemaphore(max_inflight)
        self._source = HttpsJwksSource(issuer, timeout_seconds=timeout_seconds)
        self._journal = RevocationJournal(revocation_path, issuer)
        try:
            self._verifier = RotatingJwtVerifier(issuer, ttl_seconds=ttl_seconds,
                                                 revoked_kids=self._journal.revoked)
        except BaseException:
            self._journal.close()
            raise
        self._issuer = issuer
        self._connect = connect
        self._control = threading.Lock()
        self._closed = False
        self._failed = False

    def refresh_keys(self):
        """Explicit trusted control-plane refresh; failure denies new requests."""
        with self._control:
            require(not self._closed and not self._failed)
            self._verifier.refresh(self._source)

    def invalidate_keys(self):
        with self._control:
            self._verifier.invalidate()

    def revoke_key(self, kid):
        """Deny new admissions immediately; acknowledge only after durable write.
        An unsuccessful write latches this instance closed to admissions. The
        operator must reconcile unacknowledged revocations before any restart.
        Does not cancel a transaction already admitted.
        """
        valid_kid(kid)
        with self._control:
            require(not self._closed and not self._failed)
            self._verifier.invalidate()
            try:
                self._journal.append(kid)
                self._verifier.revoke(kid)
            except BaseException:
                self._failed = True
                self._verifier.invalidate()
                raise

    def close(self):
        """Stop new admissions and release the exclusive journal lease."""
        with self._control:
            self._closed = True
            self._verifier.invalidate()
            self._journal.close()

    def settle(self, body, token):
        # A request admitted before invalidation may still complete; SQL checks
        # live sessions independently. No usable snapshot exists after close.
        # Reject overload before parsing or cryptography; never queue or retry.
        # Hold the slot through commit/rollback and connection cleanup. A denial
        # is inconclusive, not proof of cancellation. The HTTP host must also
        # bound its own workers, body buffering and outer request deadlines.
        if not self._admissions.acquire(blocking=False):
            raise GatewayRejected('fence outcome unconfirmed')
        try:
            return settle(body, token, issuer=self._issuer,
                          verify_jwt=self._verifier, connect=self._connect,
                          restricted_execution=self._restricted_execution)
        finally:
            self._admissions.release()
