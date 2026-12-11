package com.altamam.app.security

import java.util.UUID
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import com.altamam.app.security.AttendanceSyncQueue as Q
import com.altamam.app.security.ConfirmedOverrideJournal as J
import com.altamam.app.security.AttendanceSyncPreflight as P

/** Disconnected gateway contract v1. The future trusted gateway must authenticate JWT,
 * confirm explicit consent, map SQL's fenced/committed result to this flat envelope and
 * emit it only AFTER successful COMMIT. No network opener or credentials here.
 * The narrow JSON grammar accepts only ASCII unescaped string names/values, not general JSON.
 * Correlation is not cryptographic authentication; trusted evidence is supplied out of band.
 */
internal object AttendanceFenceWire {
    const val MAX_BYTES = 4096
    private const val VERSION = "attendance-fence-v1"

    /** Evidence supplied by a trusted transport, never decoded from the response body. */
    class VerifiedChannel(val sessionId: UUID, val account: Q.AccountScope,
        val authenticated: P.Evidence, val postCommit: P.Evidence,
        private val requestId: UUID, responseSha256: ByteArray) {
        // The trusted adapter supplies the digest of the authenticated, committed reply.
        private val digest = responseSha256.copyOf().also { require(it.size == 32) }
        private val used = AtomicBoolean(false)
        internal fun matches(nonce: UUID, bytes: ByteArray): Boolean =
            requestId == nonce && MessageDigest.isEqual(digest,
                MessageDigest.getInstance("SHA-256").digest(bytes))
        internal fun consume(): Boolean = used.compareAndSet(false, true)
        override fun toString() = "FenceChannel(redacted)"
    }
    sealed interface Outcome {
        class Committed internal constructor(val receipt: Q.Receipt) : Outcome
        class Fenced internal constructor(val proof: Q.FenceProof) : Outcome
    }
    private fun identity(a: Q.FenceAttempt): Map<String, String> = linkedMapOf(
        "protocol" to VERSION, "request_id" to a.lookup.nonce.toString(),
        "session_id" to a.sessionId.toString(), "organization_id" to a.key.organizationId.toString(),
        "actor_user_id" to a.actorId.toString(), "employee_id" to a.key.employeeId.toString(),
        "official_date" to a.key.officialDate.toString(), "operation_id" to a.operationId,
        "content_digest" to a.digest, "expected_revision" to a.expectedRevision
    )
    /** All fields are generated from a previously issued attempt, not user input. */
    fun request(a: Q.FenceAttempt): ByteArray = (identity(a) + ("action" to "fence"))
        .entries.joinToString(",", "{", "}") { (k,v) -> "\"$k\":\"$v\"" }.toByteArray(Charsets.US_ASCII)

    fun decode(a: Q.FenceAttempt, channel: VerifiedChannel?, status: Int, contentType: String?, body: ByteArray): Outcome? {
        if (channel == null || channel.authenticated != P.Evidence.CONFIRMED ||
            channel.postCommit != P.Evidence.CONFIRMED || channel.sessionId != a.sessionId ||
            channel.account.organizationId != a.key.organizationId || channel.account.actorId != a.actorId ||
            status != 200 || contentType == null || !contentType.equals("application/json", ignoreCase = true)) return null
        if (body.size !in 1..MAX_BYTES) return null
        // Validate and parse the same snapshot of the caller's bytes.
        val snapshot = body.copyOf()
        if (!channel.matches(a.lookup.nonce, snapshot)) return null
        val fields = parse(snapshot, 12) ?: return null
        val expected = identity(a)
        if (expected.any { (k,v) -> fields[k] != v }) return null
        val outcome = when (fields["result"]) {
            "fenced" -> if (fields.keys == expected.keys + "result") Outcome.Fenced(
                Q.FenceProof(a.key,a.operationId,a.expectedRevision,a.digest,a.actorId,P.Evidence.CONFIRMED)) else null
            "committed" -> {
                if (fields.keys != expected.keys + setOf("result","revision")) return null
                val old = a.expectedRevision.toLongOrNull() ?: return null
                if (old < 0 || old == Long.MAX_VALUE || old.toString() != a.expectedRevision) return null
                val revision = fields["revision"] ?: return null
                if (revision != (old + 1).toString()) return null
                Outcome.Committed(Q.Receipt(a.key,a.operationId,P.Content.Present(a.digest),revision,
                    a.actorId,a.expectedRevision,P.Evidence.CONFIRMED))
            }
            else -> null
        }
        return outcome?.takeIf { channel.consume() }
    }
    /** Separate read-only receipt contract. A missing or denied receipt is
     * indistinguishable from an unverifiable response; it is never a fence. */
    class ReceiptAttempt internal constructor(internal val lookup: Q.Lookup, val sessionId: UUID) {
        override fun toString() = "ReceiptAttempt(redacted)"
    }
    private fun receiptIdentity(a: ReceiptAttempt): Map<String, String> = linkedMapOf(
        "protocol" to "attendance-receipt-v1", "action" to "lookup",
        "request_id" to a.lookup.nonce.toString(), "session_id" to a.sessionId.toString(),
        "organization_id" to a.lookup.key.organizationId.toString(),
        "actor_user_id" to a.lookup.actorId.toString(), "employee_id" to a.lookup.key.employeeId.toString(),
        "official_date" to a.lookup.key.officialDate.toString(), "operation_id" to a.lookup.operationId,
        "content_digest" to a.lookup.digest, "expected_revision" to a.lookup.expectedRevision
    )
    fun receiptRequest(a: ReceiptAttempt): ByteArray = receiptIdentity(a)
        .entries.joinToString(",", "{", "}") { (k,v) -> "\"$k\":\"$v\"" }.toByteArray(Charsets.US_ASCII)

    /** Trusted transport must supply authenticated, committed read evidence
     * for this exact response. No evidence is inferred from HTTP status or JSON. */
    fun decodeReceipt(a: ReceiptAttempt, channel: VerifiedChannel?, status: Int,
        contentType: String?, body: ByteArray): Q.Receipt? {
        val l = a.lookup
        if (channel == null || channel.authenticated != P.Evidence.CONFIRMED ||
            channel.postCommit != P.Evidence.CONFIRMED || channel.sessionId != a.sessionId ||
            channel.account.organizationId != l.key.organizationId || channel.account.actorId != l.actorId ||
            status != 200 || !contentType.orEmpty().equals("application/json", ignoreCase = true) ||
            body.size !in 1..MAX_BYTES) return null
        val snapshot = body.copyOf()
        if (!channel.matches(l.nonce, snapshot)) return null
        val fields = parse(snapshot, 13) ?: return null
        val expected = receiptIdentity(a)
        if (fields.keys != expected.keys + setOf("result", "revision") ||
            expected.any { (k,v) -> fields[k] != v } || fields["result"] != "committed") return null
        val old = l.expectedRevision.toLongOrNull() ?: return null
        if (old < 0 || old == Long.MAX_VALUE || old.toString() != l.expectedRevision ||
            !l.digest.matches(Regex("[0-9a-f]{64}")) ||
            P.operationId(l.key,l.expectedRevision,l.digest) != l.operationId ||
            fields["revision"] != (old + 1).toString()) return null
        if (!channel.consume()) return null
        return Q.Receipt(l.key,l.operationId,P.Content.Present(l.digest),(old+1).toString(),
            l.actorId,l.expectedRevision,P.Evidence.CONFIRMED)
    }


    /** Independently reviewed deployment and signing key. The expected key hash
     * and deployment hash MUST come from trusted configuration, not the reply,
     * TLS peer, request, or an unreviewed host. No default approval is shipped.
     */
    class ReceiptApproval(deploymentSha256: String, publicKeyDer: ByteArray,
        expectedKeySha256: ByteArray) {
        internal val deployment = deploymentSha256
        internal val key: java.security.interfaces.RSAPublicKey
        init {
            require(deployment.matches(Regex("[0-9a-f]{64}")) && publicKeyDer.size in 1..1024 &&
                expectedKeySha256.size == 32)
            val snapshot = publicKeyDer.copyOf()
            require(MessageDigest.isEqual(MessageDigest.getInstance("SHA-256").digest(snapshot),
                expectedKeySha256.copyOf()))
            key = java.security.KeyFactory.getInstance("RSA").generatePublic(
                java.security.spec.X509EncodedKeySpec(snapshot)) as java.security.interfaces.RSAPublicKey
            require(key.modulus.bitLength() == 3072 &&
                key.publicExponent == java.math.BigInteger.valueOf(65537) &&
                MessageDigest.isEqual(snapshot, key.encoded))
        }
        override fun toString() = "ReceiptApproval(redacted)"
    }

    /** Detached signature over the exact committed response, domain and approved
     * deployment. The signer must operate only after authenticated restricted
     * lookup and successful commit. No key supplied by a server response is used.
     * This is disconnected verification, not approval of a deployed server.
     */
    fun verifyReceiptAttestation(a: ReceiptAttempt, approval: ReceiptApproval?,
        body: ByteArray, signature: ByteArray): VerifiedChannel? {
        if (approval == null || body.size !in 1..MAX_BYTES || signature.size != 384) return null
        val snapshot = body.copyOf()
        return try {
            val fields = parse(snapshot, 13) ?: return null
            val expected = receiptIdentity(a)
            val old = a.lookup.expectedRevision.toLongOrNull() ?: return null
            if (old !in 0 until Long.MAX_VALUE || old.toString() != a.lookup.expectedRevision ||
                fields != expected + mapOf("result" to "committed", "revision" to (old+1).toString()))
                return null
            val verifier = java.security.Signature.getInstance("SHA256withRSA")
            verifier.initVerify(approval.key)
            verifier.update(("altamam-receipt-attestation-v1\n" + approval.deployment + "\n")
                .toByteArray(Charsets.US_ASCII))
            verifier.update(snapshot)
            if (!verifier.verify(signature.copyOf())) return null
            VerifiedChannel(a.sessionId, Q.AccountScope(a.lookup.key.organizationId,a.lookup.actorId),
                P.Evidence.CONFIRMED, P.Evidence.CONFIRMED, a.lookup.nonce,
                MessageDigest.getInstance("SHA-256").digest(snapshot))
        } catch (_: Exception) { null }
        finally { snapshot.fill(0) }
    }

    // Separate protocol: a generic attendance receipt cannot settle an override ticket.
    sealed interface OverrideOutcome {
        class Committed internal constructor(val receipt: Q.Receipt) : OverrideOutcome
        class Fenced internal constructor(val proof: J.FenceProof) : OverrideOutcome
    }
    private fun overrideIdentity(a: J.FenceAttempt): Map<String, String> = linkedMapOf(
        "protocol" to "attendance-override-fence-v1", "request_id" to a.nonce.toString(),
        "session_id" to a.sessionId.toString(), "organization_id" to a.key.organizationId.toString(),
        "actor_user_id" to a.actorId.toString(), "employee_id" to a.key.employeeId.toString(),
        "official_date" to a.key.officialDate.toString(), "operation_id" to a.operationId,
        "content_digest" to a.content.digest, "expected_revision" to a.expectedRevision,
        "original_session_id" to a.originalSessionId.toString(), "ticket_id" to a.ticketId.toString(),
        "status_id" to a.statusId.toString(), "base_revision" to a.baseRevision.toString()
    )
    fun overrideRequest(a: J.FenceAttempt): ByteArray = (overrideIdentity(a) + ("action" to "fence"))
        .entries.joinToString(",", "{", "}") { (k,v) -> "\"$k\":\"$v\"" }.toByteArray(Charsets.US_ASCII)

    /** Future adapter must verify the SQL result and the exact original ticket before
     * mapping it to this envelope, only after COMMIT. This is not a network client. */
    fun decodeOverride(a: J.FenceAttempt, channel: VerifiedChannel?, status: Int,
        contentType: String?, body: ByteArray): OverrideOutcome? {
        if (channel == null || channel.authenticated != P.Evidence.CONFIRMED ||
            channel.postCommit != P.Evidence.CONFIRMED || channel.sessionId != a.sessionId ||
            channel.account.organizationId != a.key.organizationId || channel.account.actorId != a.actorId ||
            status != 200 || contentType == null || !contentType.equals("application/json", ignoreCase = true) ||
            body.size !in 1..MAX_BYTES) return null
        val snapshot = body.copyOf()
        if (!channel.matches(a.nonce, snapshot)) return null
        val fields = parse(snapshot, 16) ?: return null
        val expected = overrideIdentity(a)
        if (expected.any { (k,v) -> fields[k] != v }) return null
        val old = a.expectedRevision.toLongOrNull() ?: return null
        if (a.baseRevision < 0 || old <= a.baseRevision || old == Long.MAX_VALUE || old.toString() != a.expectedRevision ||
            P.statusDigest(a.statusId) != a.content || P.operationId(a.key,a.expectedRevision,a.content.digest) != a.operationId) return null
        val outcome = when (fields["result"]) {
            "fenced" -> if (fields.keys == expected.keys + "result") OverrideOutcome.Fenced(
                J.FenceProof(a.key,a.operationId,a.expectedRevision,a.content,a.actorId,a.originalSessionId,
                    a.ticketId,a.sessionId,a.nonce,P.Evidence.CONFIRMED)) else null
            "committed" -> if (fields.keys == expected.keys + setOf("result","revision") &&
                fields["revision"] == (old + 1).toString()) OverrideOutcome.Committed(
                Q.Receipt(a.key,a.operationId,a.content,(old+1).toString(),a.actorId,a.expectedRevision,P.Evidence.CONFIRMED)) else null
            else -> null
        }
        return outcome?.takeIf { channel.consume() }
    }
    // Linear parser, bounded before allocation; duplicate keys, escapes, nesting, null,
    // numbers, controls inside strings, BOM and trailing data are rejected.
    private fun parse(body: ByteArray, maxFields: Int): Map<String,String>? {
        if (body.size !in 1..MAX_BYTES || body.any { b -> b.toInt() !in 0..127 }) return null
        val s = body.toString(Charsets.US_ASCII)
        var i = 0
        fun ws() { while (i < s.length && s[i] in " \t\r\n") i++ }
        fun take(c: Char): Boolean { ws(); if (i >= s.length || s[i] != c) return false; i++; return true }
        fun str(): String? {
            if (!take('"')) return null
            val start = i
            while (i < s.length && s[i] != '"') {
                if (s[i].code !in 32..126 || s[i] == '\\' || i-start >= 256) return null
                i++
            }
            if (i == s.length) return null
            return s.substring(start,i++)
        }
        if (!take('{')) return null
        val map = linkedMapOf<String,String>()
        while (true) {
            val key = str() ?: return null
            if (!take(':')) return null
            val value = str() ?: return null
            if (map.size >= maxFields || map.put(key,value) != null) return null
            if (take('}')) break
            if (!take(',')) return null
        }
        ws()
        return map.takeIf { i == s.length }
    }
}
