"""Offline authority adapter for Android v1 reference and recovery wire formats.
The authorization callback is a trusted server boundary, NOT a request parameter.
No HTTP route, production key provisioning, or live authentication is supplied.
"""
import time
import hashlib
import uuid

from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import padding, rsa

from migration_reference_registry import Registry, require, ident

STATE_DOMAIN = b'AlTamam/migration-reference/v1\0'
RECOVERY_TEXT = b'AlTamam/migration-recovery-review/v1'
RECOVERY_DOMAIN = len(RECOVERY_TEXT).to_bytes(4, 'big') + RECOVERY_TEXT
DECISION_TEXT = b'AlTamam/migration-decision-review/v1'
DECISION_DOMAIN = len(DECISION_TEXT).to_bytes(4, 'big') + DECISION_TEXT
STATE_WIRE = {'RESERVED': 1, 'APPROVED': 2, 'REVOKED': 3, 'CONFLICT': 4}


def parse(request, prefix, extra):
    require(type(request) is bytes and len(request) == len(prefix) + 96 + extra
            and request.startswith(prefix))
    body = request[len(prefix):]
    org, lineage = (uuid.UUID(bytes=body[i:i+16]) for i in (0, 16))
    ident(org); ident(lineage)
    return org, lineage, body[32:64], body[96:]


class ReferenceSigner:
    def __init__(self, registry, private_key, authorize, *, reviewer=None, key_guard=None):
        require(isinstance(registry, Registry) and isinstance(private_key, rsa.RSAPrivateKey)
                and 3072 <= private_key.key_size <= 4096
                and private_key.public_key().public_numbers().e >= 65537 and callable(authorize))
        if registry.anchor is not None:
            fingerprint = hashlib.sha256(private_key.public_key().public_bytes(
                serialization.Encoding.DER, serialization.PublicFormat.SubjectPublicKeyInfo)).digest()
            require(fingerprint == registry.anchor.key_fingerprint)
        if reviewer is not None:
            from migration_review_bridge import JvmReviewBridge
            require(registry.anchor is not None and isinstance(reviewer, JvmReviewBridge)
                    and reviewer.key_fingerprint == registry.anchor.key_fingerprint)
        self._registry, self._key, self._authorize = registry, private_key, authorize
        self._reviewer = reviewer
        require(key_guard is None or callable(key_guard))
        self._key_guard = key_guard
        self._checked_key()

    def _checked_key(self):
        if self._key_guard is None: return self._key
        key = self._key_guard()
        require(isinstance(key,rsa.RSAPrivateKey) and
                key.public_key().public_numbers()==self._key.public_key().public_numbers())
        return key

    def _sign(self, request, payload):
        return self._checked_key().sign(request + payload, padding.PKCS1v15(), hashes.SHA256())

    def state(self, request, authentication):
        org, lineage, commitment, _ = parse(request, STATE_DOMAIN, 0)
        with self._registry._transaction() as db:
            # Trusted callback must verify fresh authentication, current root membership,
            # and scope independently. Only its returned UUID is accepted.
            actor = ident(self._authorize(authentication, org, lineage))
            row = self._registry._scope(db, org.bytes, lineage.bytes)
            require(row is not None and row[1] == actor)
            state = row[2] if row[0] == commitment else 'CONFLICT'
            signature = self._sign(request, bytes([STATE_WIRE[state]]))
            self._registry._event(db, org.bytes, lineage.bytes, 'STATE_SIGNED')
        return state, signature

    def recovery(self, request, authentication):
        org, lineage, commitment, extra = parse(request, RECOVERY_DOMAIN, 64)
        actor, ticket = (uuid.UUID(bytes=extra[i:i+16]) for i in (0, 16))
        actor_id, ticket_id = ident(actor), ident(ticket)
        reason = extra[32:]
        with self._registry._transaction() as db:
            require(ident(self._authorize(authentication, org, lineage)) == actor_id)
            require(self._registry._scope(db, org.bytes, lineage.bytes) == (commitment, actor_id, 'APPROVED'))
            row = db.execute('SELECT org,lineage,commitment,actor,reason,issued,used FROM tickets WHERE id=?', (ticket_id,)).fetchone()
            now = int(time.time())
            require(row is not None and row[:5] == (org.bytes, lineage.bytes, commitment, actor_id, reason)
                    and row[6] is None and 0 <= now-row[5] <= self._registry.TTL)
            require(db.execute('UPDATE tickets SET used=? WHERE id=? AND used IS NULL', (now, ticket_id)).rowcount == 1)
            signature = self._sign(request, b'\x01')
            self._registry._event(db, org.bytes, lineage.bytes, 'TICKET_CONSUMED', ticket_id)
        # No signature leaves the transaction until commit succeeds.
        return signature

    def decision_review(self, request, authentication, *, verified_review=None):
        """Sign only a reserved/approved exact plan independently rebuilt by a trusted
        reviewer. verified_review is a server-owned callback, never a request field;
        it must validate documents, actual decisions and policy and return the complete
        plan commitment including the reviewer and reference-key identity. No state
        transition, permission to write or production authentication is implemented.
        """
        org, lineage, commitment, extra = parse(request, DECISION_DOMAIN, 16)
        actor = uuid.UUID(bytes=extra)
        actor_id = ident(actor)
        if self._reviewer is not None:
            require(verified_review is None)
            verified_review = self._reviewer
        # Legacy unconfigured prototype callback is retained for offline tests only.
        # Never expose it as an HTTP request argument.
        require(callable(verified_review))
        with self._registry._transaction() as db:
            require(ident(self._authorize(authentication, org, lineage)) == actor_id)
            row = self._registry._scope(db, org.bytes, lineage.bytes)
            require(row is not None and row[:2] == (commitment, actor_id)
                    and row[2] in ('RESERVED', 'APPROVED'))
            # Do not give the callback the client commitment to echo back.
            observed = verified_review(org, lineage, actor)
            require(type(observed) is bytes and len(observed) == 32 and observed == commitment)
            signature = self._sign(request, b'\x01')
            self._registry._event(db, org.bytes, lineage.bytes, 'DECISION_REVIEW_SIGNED')
        return signature
