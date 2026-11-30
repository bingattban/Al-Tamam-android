package com.altamam.app.data.local

import android.os.SystemClock
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.Signature
import java.security.interfaces.RSAPublicKey
import java.util.concurrent.atomic.AtomicBoolean

/** Independent current trust check, not a cached JWT, signature, or response field.
 * The provider must independently authenticate the status source, enforce freshness,
 * check scope and revocation, and fail closed on unavailability. No network provider
 * is implemented here. A successful check is not permission to migrate or write.
 */
internal class MigrationReferenceTrust(private val pin: ByteArray,
    private val current: (MigrationIdentityMap.Scope, ByteArray) -> Boolean) {
    private val expected = pin.copyOf().also { check(it.size == 32) }
    fun checkCurrent(key: RSAPublicKey, scope: MigrationIdentityMap.Scope) {
        val fingerprint = MessageDigest.getInstance("SHA-256").digest(key.encoded)
        check(MessageDigest.isEqual(expected, fingerprint))
        check(current(scope, fingerprint.copyOf()))
    }
}

/** Offline protocol for a future independently authenticated approval authority.
 * No endpoint, key pin provisioning, remote state or recovery authorization is implemented.
 * Caller must supply a trusted public key and independently pinned scope, never from the plan
 * or the response. The authority must sign only its current durable state for the exact
 * commitment, after authorization; a valid signature is not proof those duties were performed.
 */
internal object MigrationApprovalReference {
    enum class State(val wire: Byte) { RESERVED(1), APPROVED(2), REVOKED(3), CONFLICT(4) }
    enum class Decision { INITIAL_REVIEW_REQUIRED, MATCH_CONFIRMED, RECOVERY_REQUIRED, BLOCKED }
    class Rejected : IllegalStateException("Migration reference rejected")
    private val domain = "AlTamam/migration-reference/v1\u0000".toByteArray(Charsets.US_ASCII)
    private const val MAX_AGE_MS = 60_000L

    /** A process-local one-use challenge. A failed response also consumes it. */
    class Challenge private constructor(private val key: RSAPublicKey,
        private val request: ByteArray, private val started: Long,
        private val expected: MigrationIdentityMap.Scope, private val plan: MigrationCalendarPreview.Plan,
        private val trust: MigrationReferenceTrust?) {
        private val consumed = AtomicBoolean(false)
        fun requestBytes(): ByteArray = request.copyOf()
        fun assess(state: State, signature: ByteArray, local: MigrationApprovalKeyStore,
                   checkpoint: () -> Unit): Decision = guarded {
            check(consumed.compareAndSet(false, true))
            fun fresh() { check(SystemClock.elapsedRealtime() - started in 0..MAX_AGE_MS) }
            fresh(); checkpoint(); trust?.checkCurrent(key, expected); fresh()
            check(signature.size == (key.modulus.bitLength() + 7) / 8)
            val verified = Signature.getInstance("SHA256withRSA").run {
                initVerify(key); update(request); update(state.wire); verify(signature.copyOf())
            }
            check(verified); fresh(); checkpoint()
            val status = local.inspectPlan(expected, plan, checkpoint)
            fresh(); checkpoint(); trust?.checkCurrent(key, expected); fresh()
            when (state) {
                State.RESERVED -> if (status == MigrationApprovalKeyStore.LocalState.EMPTY)
                    Decision.INITIAL_REVIEW_REQUIRED else Decision.RECOVERY_REQUIRED
                State.APPROVED -> if (status == MigrationApprovalKeyStore.LocalState.MATCHING)
                    Decision.MATCH_CONFIRMED else Decision.RECOVERY_REQUIRED
                State.REVOKED, State.CONFLICT -> Decision.BLOCKED
            }
        }
        override fun toString() = "MigrationReferenceChallenge(redacted)"
        companion object {
            internal fun create(key: RSAPublicKey, expected: MigrationIdentityMap.Scope,
                plan: MigrationCalendarPreview.Plan, trust: MigrationReferenceTrust?, checkpoint: () -> Unit): Challenge = guarded {
                check(expected == plan.source.review.identity.scope)
                check(key.modulus.bitLength() in 3072..4096 && key.publicExponent >= java.math.BigInteger.valueOf(65537))
                checkpoint(); trust?.checkCurrent(key, expected)
                val digest = MigrationApprovalStore.planCommitment(plan, checkpoint)
                try {
                    val nonce = ByteArray(32).also { SecureRandom().nextBytes(it) }
                    val bytes = ByteBuffer.allocate(domain.size + 16 + 16 + 32 + 32)
                        .put(domain).putLong(expected.organization.mostSignificantBits)
                        .putLong(expected.organization.leastSignificantBits)
                        .putLong(expected.sourceLineage.mostSignificantBits)
                        .putLong(expected.sourceLineage.leastSignificantBits).put(digest).put(nonce).array()
                    checkpoint(); Challenge(key, bytes, SystemClock.elapsedRealtime(), expected, plan, trust)
                } finally { digest.fill(0) }
            }
        }
    }
    fun challenge(key: RSAPublicKey, expected: MigrationIdentityMap.Scope,
        plan: MigrationCalendarPreview.Plan, trust: MigrationReferenceTrust? = null, checkpoint: () -> Unit): Challenge =
        Challenge.create(key, expected, plan, trust, checkpoint)

    private inline fun <T> guarded(block: () -> T): T = try { block() }
        catch (_: Exception) { throw Rejected() }
}
