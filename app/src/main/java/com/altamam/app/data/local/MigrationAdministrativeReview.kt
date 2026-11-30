package com.altamam.app.data.local

import android.os.SystemClock
import com.altamam.app.security.CloudProvisioningPolicy
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.Signature
import java.security.interfaces.RSAPublicKey
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/** Offline verification of two different signed administrative attestations. No recovery
 * mutation, credential provisioning, network, or write authorization. A future trusted
 * authority must independently authenticate, read durable state and enforce server policy.
 * Neither a valid signature nor matching email alone establishes account ownership. */
internal object MigrationAdministrativeReview {
    class Rejected : IllegalStateException("Migration administrative review rejected")
    enum class Decision { RECOVERY_REVIEW_CONFIRMED, AUTH_INVENTORY_MATCHED }
    private const val MAX_AGE_MS = 60_000L
    private val NIL = UUID(0, 0)
    private const val MAX_ACCOUNTS = 250_000
    private const val MAX_SCOPE = 250_000L
    private inline fun <T> guarded(block: () -> T): T = try { block() }
        catch (_: Exception) { throw Rejected() }
    private fun DataOutputStream.uuid(id: UUID) { writeLong(id.mostSignificantBits); writeLong(id.leastSignificantBits) }
    private fun DataOutputStream.text(value: String) {
        val bytes = value.toByteArray(Charsets.UTF_8)
        check(bytes.size in 1..4096 && bytes.toString(Charsets.UTF_8) == value && '\u0000' !in value)
        writeInt(bytes.size); write(bytes)
    }
    private fun encode(block: DataOutputStream.() -> Unit): ByteArray = ByteArrayOutputStream().let { bytes ->
        DataOutputStream(bytes).use(block); bytes.toByteArray()
    }
    private fun keyCheck(key: RSAPublicKey) {
        check(key.modulus.bitLength() in 3072..4096 && key.publicExponent >= java.math.BigInteger.valueOf(65537))
    }
    private fun request(domain: String, key: RSAPublicKey, expected: MigrationIdentityMap.Scope,
                        plan: MigrationCalendarPreview.Plan, extra: ByteArray, checkpoint: () -> Unit): ByteArray {
        keyCheck(key); check(expected == plan.source.review.identity.scope)
        val digest = MigrationApprovalStore.planCommitment(plan, checkpoint)
        return try {
            val nonce = ByteArray(32).also { SecureRandom().nextBytes(it) }
            encode { text(domain); uuid(expected.organization); uuid(expected.sourceLineage); write(digest); write(nonce); write(extra) }
                .also { checkpoint() }
        } finally { digest.fill(0) }
    }
    private class OneUse(private val key: RSAPublicKey, private val bytes: ByteArray,
        private val scope: MigrationIdentityMap.Scope, private val trust: MigrationReferenceTrust?) {
        init { trust?.checkCurrent(key, scope) }
        fun checkTrust() { trust?.checkCurrent(key, scope); fresh() }
        private val start = SystemClock.elapsedRealtime()
        private val consumed = AtomicBoolean(false)
        fun requestBytes() = bytes.copyOf()
        fun fresh() { check(SystemClock.elapsedRealtime() - start in 0..MAX_AGE_MS) }
        fun consume(checkpoint: () -> Unit) { check(consumed.compareAndSet(false, true)); fresh(); checkpoint(); checkTrust() }
        fun verify(payload: ByteArray, signature: ByteArray, checkpoint: () -> Unit) {
            fresh(); checkpoint(); check(signature.size == (key.modulus.bitLength()+7)/8)
            check(Signature.getInstance("SHA256withRSA").run {
                initVerify(key); update(bytes); update(payload); verify(signature.copyOf())
            }); fresh(); checkpoint()
        }
    }

    /** Request binds the active root from the reviewed plan, a durable authority-issued
     * ticket ID and a digest of the reviewed reason. The authority must confirm recent
     * reauthentication, actual root membership, APPROVED current reference state,
     * same plan, durable audit and ticket reservation; otherwise it must not sign 1.
     * This result is only evidence for review, not a reusable recovery capability. */
    class RecoveryChallenge private constructor(private val proof: OneUse,
        private val scope: MigrationIdentityMap.Scope, private val plan: MigrationCalendarPreview.Plan) {
        fun requestBytes() = proof.requestBytes()
        fun assess(signature: ByteArray, local: MigrationApprovalKeyStore, checkpoint: () -> Unit): Decision = guarded {
            proof.consume(checkpoint)
            proof.verify(byteArrayOf(1), signature, checkpoint)
            var cancelled = false
            val status = local.inspectPlan(scope, plan) {
                try { checkpoint() } catch (e: Exception) { cancelled = true; throw e }
            }
            check(!cancelled && status != MigrationApprovalKeyStore.LocalState.MATCHING)
            checkpoint(); proof.checkTrust(); Decision.RECOVERY_REVIEW_CONFIRMED
        }
        override fun toString() = "MigrationRecoveryChallenge(redacted)"
        companion object {
            internal fun create(key: RSAPublicKey, scope: MigrationIdentityMap.Scope, plan: MigrationCalendarPreview.Plan,
                actor: UUID, ticket: UUID, reasonDigest: ByteArray, trust: MigrationReferenceTrust?, checkpoint: () -> Unit): RecoveryChallenge = guarded {
                check(actor != NIL && ticket != NIL && reasonDigest.size == 32)
                val root = plan.accounts.single { it.role == "super_admin" }
                check(root.active && root.authId == actor && root.linkedEmployee == null && root.employeeScope.isEmpty())
                val extra = encode { uuid(actor); uuid(ticket); write(reasonDigest.copyOf()) }
                RecoveryChallenge(OneUse(key, request("AlTamam/migration-recovery-review/v1", key, scope, plan, extra, checkpoint),scope,trust),scope,plan)
            }
        }
    }
    fun recoveryChallenge(key: RSAPublicKey, scope: MigrationIdentityMap.Scope, plan: MigrationCalendarPreview.Plan,
        actor: UUID, ticket: UUID, reasonDigest: ByteArray, trust: MigrationReferenceTrust? = null, checkpoint: () -> Unit) =
        RecoveryChallenge.create(key,scope,plan,actor,ticket,reasonDigest,trust,checkpoint)

    private fun sealedDecisionPlan(key: RSAPublicKey, documented: MigrationAcceptanceReview.DocumentedPlan,
        actor: UUID): MigrationCalendarPreview.Plan {
        keyCheck(key)
        val base = documented.plan
        val root = base.accounts.single { it.role == "super_admin" }
        check(actor != NIL && root.authId == actor && root.active && root.linkedEmployee == null && root.employeeScope.isEmpty())
        val seal = MessageDigest.getInstance("SHA-256").digest(encode {
            text("AlTamam/migration-decision-actor/v1"); uuid(actor)
            val encodedKey = key.encoded
            check(encodedKey.size in 1..4096)
            write(MessageDigest.getInstance("SHA-256").digest(encodedKey))
        })
        val plan = base.withDispositionSeal(seal)
        return plan
    }

    /** Reference-side recomputation from independently retrieved input, never a client
     * commitment. The caller must own the source, choices, documents and key pin;
     * this is not a repository, authenticated service or proof of historical truth. */
    fun rebuildDecisionCommitment(key: RSAPublicKey, trustedKeyFingerprint: ByteArray,
        scope: MigrationIdentityMap.Scope, snapshot: MigrationSourceSnapshot.Snapshot,
        snapshotId: UUID, bindings: List<MigrationFieldProjection.AccountBinding>,
        authors: Map<String, String>, archivedNotes: Set<String>, day: java.time.LocalDate,
        decisions: List<MigrationAcceptanceReview.Decision>, documents: List<MigrationAcceptanceReview.Document>,
        actor: UUID, checkpoint: () -> Unit): ByteArray = guarded {
        keyCheck(key)
        check(trustedKeyFingerprint.size == 32 && MessageDigest.isEqual(trustedKeyFingerprint.copyOf(),
            MessageDigest.getInstance("SHA-256").digest(key.encoded)))
        val stableBindings = bindings.map { it.copy(scope = it.scope?.toList()) }
        val stableAuthors = LinkedHashMap(authors)
        val archive = HashSet(archivedNotes)
        val stableDecisions = decisions.toList()
        val copies = mutableListOf<MigrationAcceptanceReview.Document>()
        try {
            var total = 0L
            check(documents.size == stableDecisions.size)
            for (doc in documents) {
                check(doc.bytes.size in 1..65536)
                total += doc.bytes.size; check(total <= 16L * 1024 * 1024)
                copies += MigrationAcceptanceReview.Document(doc.key, doc.bytes.copyOf())
            }
            val source = MigrationIntegratedReview.approve(scope, snapshot, checkpoint)
            val report = MigrationAcceptanceReview.inspect(source, snapshot, snapshotId, archive, checkpoint)
            val documented = report.bindDocuments(snapshot, stableBindings, stableAuthors, day, stableDecisions, copies, checkpoint)
            val plan = sealedDecisionPlan(key, documented, actor)
            MigrationApprovalStore.planCommitment(plan, checkpoint)
        } finally { copies.forEach { it.bytes.fill(0) } }
    }

    /** Independent authority must authenticate the current root and verify the actual
     * review documents and decisions, not sign a client-supplied digest blindly.
     * Only a matching signed response produces this distinctly sealed review plan.
     * No live authority, recovery or write permission is implied. */
    class DecisionChallenge private constructor(private val proof: OneUse,
        private val plan: MigrationCalendarPreview.Plan) {
        fun requestBytes() = proof.requestBytes()
        fun assess(signature: ByteArray, checkpoint: () -> Unit): MigrationCalendarPreview.Plan = guarded {
            proof.consume(checkpoint)
            proof.verify(byteArrayOf(1), signature, checkpoint)
            checkpoint(); proof.checkTrust(); plan
        }
        override fun toString() = "MigrationDecisionChallenge(redacted)"
        companion object {
            internal fun create(key: RSAPublicKey, scope: MigrationIdentityMap.Scope,
                documented: MigrationAcceptanceReview.DocumentedPlan, actor: UUID,
                trust: MigrationReferenceTrust?, checkpoint: () -> Unit): DecisionChallenge = guarded {
                val plan = sealedDecisionPlan(key, documented, actor)
                val extra = encode { uuid(actor) }
                DecisionChallenge(OneUse(key, request("AlTamam/migration-decision-review/v1", key,
                    scope, plan, extra, checkpoint),scope,trust), plan)
            }
        }
    }
    fun decisionChallenge(key: RSAPublicKey, scope: MigrationIdentityMap.Scope,
        documented: MigrationAcceptanceReview.DocumentedPlan, actor: UUID, trust: MigrationReferenceTrust? = null, checkpoint: () -> Unit) =
        DecisionChallenge.create(key, scope, documented, actor, trust, checkpoint)

    /** Independently observed complete staged organization inventory. EnrollmentVerified
     * must be established by the authority using its trusted enrollment record, not email
     * comparison or user-editable metadata. Active is the membership flag, not live login
     * eligibility (leave, session revocation and organization status are separate gates). */
    data class AuthObservation(val organization: UUID, val authId: UUID, val email: String,
        val role: String, val active: Boolean, val linkedEmployee: UUID?, val employeeScope: List<UUID>,
        val enrollmentVerified: Boolean, val anonymous: Boolean) {
        override fun toString() = "MigrationAuthObservation(redacted)"
    }
    /** Canonical digest of a complete, independently read inventory. Signature binds the
     * observed digest to a fresh challenge; the receiver still compares to expected data.
     * Do not filter out unexpected memberships, missing Auth users or scope rows. */
    internal fun inventoryDigest(rows: List<AuthObservation>, checkpoint: () -> Unit): ByteArray = guarded {
        check(rows.size in 1..MAX_ACCOUNTS)
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(encode { text("AlTamam/migration-auth-inventory/v1"); writeInt(rows.size) })
        var total = 0L; val ids = hashSetOf<UUID>(); val emails = hashSetOf<String>()
        for (r in rows.sortedBy { it.authId.toString() }) {
            checkpoint(); total += r.employeeScope.size; check(total <= MAX_SCOPE)
            check(r.organization != NIL && r.authId != NIL && ids.add(r.authId) && emails.add(r.email))
            check(r.role in setOf("super_admin", "admin", "supervisor"))
            check(r.linkedEmployee != NIL && r.employeeScope.none { it == NIL } && r.employeeScope.toSet().size == r.employeeScope.size)
            digest.update(encode {
                uuid(r.organization); uuid(r.authId); text(r.email); text(r.role); writeBoolean(r.active)
                writeBoolean(r.linkedEmployee != null); r.linkedEmployee?.let { uuid(it) }
                writeInt(r.employeeScope.size); r.employeeScope.sortedBy(UUID::toString).forEach { uuid(it) }
                writeBoolean(r.enrollmentVerified); writeBoolean(r.anonymous)
            })
        }
        checkpoint(); digest.digest()
    }
    class AuthChallenge private constructor(private val proof: OneUse, private val expectedDigest: ByteArray) {
        fun requestBytes() = proof.requestBytes()
        fun assess(observed: List<AuthObservation>, signature: ByteArray, checkpoint: () -> Unit): Decision = guarded {
            // Consume before copying or validating any untrusted evidence.
            proof.consume(checkpoint)
            check(observed.size in 1..MAX_ACCOUNTS)
            var total = 0L
            val stable = observed.map { r ->
                total += r.employeeScope.size; check(total <= MAX_SCOPE)
                r.copy(employeeScope = r.employeeScope.toList())
            }
            val actual = inventoryDigest(stable, checkpoint)
            proof.verify(actual, signature, checkpoint)
            check(MessageDigest.isEqual(actual, expectedDigest))
            checkpoint(); proof.checkTrust(); Decision.AUTH_INVENTORY_MATCHED
        }
        override fun toString() = "MigrationAuthChallenge(redacted)"
        companion object {
            internal fun create(key: RSAPublicKey, scope: MigrationIdentityMap.Scope,
                plan: MigrationCalendarPreview.Plan, trust: MigrationReferenceTrust?, checkpoint: () -> Unit): AuthChallenge = guarded {
                check(scope == plan.source.review.identity.scope)
                val expected = plan.accounts.map { b ->
                    checkpoint()
                    AuthObservation(scope.organization, b.authId, checkNotNull(CloudProvisioningPolicy.candidateEmail(b.username)),
                        b.role,b.active,b.linkedEmployee,b.employeeScope.toList(),true,false)
                }
                val digest = inventoryDigest(expected, checkpoint)
                AuthChallenge(OneUse(key,request("AlTamam/migration-auth-review/v1",key,scope,plan,ByteArray(0),checkpoint),scope,trust),digest)
            }
        }
    }
    fun authChallenge(key: RSAPublicKey, scope: MigrationIdentityMap.Scope, plan: MigrationCalendarPreview.Plan,
        trust: MigrationReferenceTrust? = null, checkpoint: () -> Unit) = AuthChallenge.create(key,scope,plan,trust,checkpoint)
}
