package com.altamam.app.security

import java.io.ByteArrayOutputStream
import java.net.URI
import java.net.URL
import java.time.LocalDate
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.HttpsURLConnection

/** Isolated client for the ordinary edit protocol. No default network opener,
 * production activation, token storage, local DB update or automatic retry.
 * The trusted composition must supply a separately approved gateway origin,
 * a currently verified session and an invalidation callback. Server-side
 * JWT, membership, ticket and receipt checks remain authoritative.
 */
internal class AttendanceEditClient(
    approvedOrigin: String,
    private val session: Session,
    private val isCurrent: () -> Boolean,
    private val open: ((URL) -> HttpsURLConnection)? = null
) {
    class Session(val organizationId: UUID, val actorId: UUID, val sessionId: UUID,
                  internal val accessToken: String) {
        init {
            require(listOf(organizationId, actorId, sessionId).all { it != UUID(0, 0) })
            require(accessToken.length in 5..16384 &&
                accessToken.matches(Regex("[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+")))
        }
        override fun toString() = "EditSession(redacted)"
    }

    class Ticket internal constructor(internal val owner: Any, val employeeId: UUID,
        val day: LocalDate, internal val ticketId: UUID, val baseRevision: Long,
        val currentStatusId: UUID?) {
        internal val used = AtomicBoolean(false)
        override fun toString() = "EditTicket(redacted)"
    }

    sealed interface Result {
        class Opened(val ticket: Ticket) : Result {
            override fun toString() = "EditOpened(redacted)"
        }
        class Committed(val revision: Long, val statusId: UUID) : Result {
            override fun toString() = "EditCommitted(redacted)"
        }
        class Conflict(val revision: Long, val currentStatusId: UUID, val previousRole: String?,
                       val operationLabel: String, val canOverride: Boolean) : Result {
            override fun toString() = "EditConflict(redacted)"
        }
        data object NotSent : Result
        /** No final evidence: not permission to resend or proof of rollback. */
        data object Unconfirmed : Result
    }

    private val owner = Any()
    private val busy = AtomicBoolean(false)
    private val target = approvedTarget(approvedOrigin)

    fun begin(employeeId: UUID, day: LocalDate): Result {
        if (employeeId == UUID(0, 0) || day.year !in 1..9999) return Result.NotSent
        return singleFlight {
            val fields = common("begin", employeeId, day)
            exchange(fields) { data ->
                require(data.keys == fields.keys + setOf("result", "ticket_id", "revision", "current_status_id"))
                require(data["result"] == "opened")
                val rev = revision(data["revision"])
                val status = currentStatus(data["current_status_id"], rev)
                Result.Opened(Ticket(owner, employeeId, day, uuid(data["ticket_id"]), rev, status))
            }
        }
    }

    /** Explicit selection only. A ticket may be sent once, including ambiguous
     * transport failure. No implicit conflict override or fresh-ticket retry. */
    fun submit(ticket: Ticket, statusId: UUID): Result {
        if (ticket.owner !== owner || statusId == UUID(0, 0)) return Result.NotSent
        return singleFlight {
            if (!ticket.used.compareAndSet(false, true)) return@singleFlight Result.NotSent
            val expected = ticket.baseRevision.toString()
            val digest = AttendanceSyncPreflight.statusDigest(statusId).digest
            val key = AttendanceSyncPreflight.Key(session.organizationId, ticket.employeeId, ticket.day)
            val fields = common("submit", ticket.employeeId, ticket.day) + mapOf(
                "ticket_id" to ticket.ticketId.toString(), "status_id" to statusId.toString(),
                "expected_revision" to expected, "content_digest" to digest,
                "operation_id" to AttendanceSyncPreflight.operationId(key, expected, digest))
            exchange(fields) { data ->
                when (data["result"]) {
                    "committed" -> {
                        require(data.keys == fields.keys + setOf("result", "revision"))
                        require(data["revision"] == (ticket.baseRevision + 1).toString())
                        Result.Committed(ticket.baseRevision + 1, statusId)
                    }
                    "conflict" -> {
                        require(data.keys == fields.keys + setOf("result", "revision", "current_status_id",
                            "previous_role", "operation_label", "can_override"))
                        val rev = revision(data["revision"])
                        require(rev > ticket.baseRevision)
                        val current = requireNotNull(currentStatus(data["current_status_id"], rev))
                        val role = data["previous_role"]
                        require(role == null || role in setOf("super_admin", "admin", "supervisor"))
                        val allowed = data["can_override"] as? Boolean ?: error("Invalid conflict")
                        require(!allowed || role != null)
                        val label = data["operation_label"] as? String ?: error("Invalid conflict")
                        require(label.length in 1..1024 && label.none { it.code < 32 || it.code == 127 })
                        Result.Conflict(rev, current, role as String?, label, allowed)
                    }
                    else -> Result.Unconfirmed
                }
            }
        }
    }

    private fun singleFlight(block: () -> Result): Result {
        if (open == null || !current() || !busy.compareAndSet(false, true)) return Result.NotSent
        return try {
            if (!current()) Result.NotSent else block()
        } catch (_: Exception) {
            Result.Unconfirmed
        } finally { busy.set(false) }
    }

    private fun current(): Boolean = try { isCurrent() } catch (_: Exception) { false }

    private fun common(action: String, employee: UUID, day: LocalDate): Map<String,String> = linkedMapOf(
        "protocol" to "attendance-edit-v1", "action" to action, "request_id" to UUID.randomUUID().toString(),
        "session_id" to session.sessionId.toString(), "organization_id" to session.organizationId.toString(),
        "actor_user_id" to session.actorId.toString(), "employee_id" to employee.toString(),
        "official_date" to day.toString())

    private fun exchange(fields: Map<String,String>, decode: (Map<String,Any?>) -> Result): Result {
        val body = fields.entries.joinToString(",", "{", "}") { (k,v) -> "\"$k\":\"$v\"" }
            .toByteArray(Charsets.US_ASCII)
        var conn: HttpsURLConnection? = null
        try {
            if (!current()) return Result.NotSent
            val connection = requireNotNull(open)(target)
            conn = connection
            if (connection.url.toExternalForm() != target.toExternalForm()) return Result.NotSent
            connection.instanceFollowRedirects = false
            connection.connectTimeout = 10_000
            connection.readTimeout = 30_000
            connection.useCaches = false
            connection.requestMethod = "POST"
            connection.setRequestProperty("Authorization", "Bearer " + session.accessToken)
            connection.setRequestProperty("Content-Type", "application/json")
            connection.setRequestProperty("Accept", "application/json")
            connection.setRequestProperty("Cache-Control", "no-store")
            connection.setRequestProperty("Accept-Encoding", "identity")
            connection.doOutput = true
            connection.setFixedLengthStreamingMode(body.size)
            if (!current()) return Result.NotSent
            connection.outputStream.use { it.write(body) }
            if (connection.responseCode != 200 ||
                !connection.contentType.orEmpty().equals("application/json", ignoreCase = true) ||
                (!connection.contentEncoding.isNullOrBlank() &&
                    !connection.contentEncoding.equals("identity", ignoreCase = true))) return Result.Unconfirmed
            val length = connection.contentLengthLong
            if (length !in 1L..MAX_BYTES.toLong()) return Result.Unconfirmed
            val bytes = connection.inputStream.use { input ->
                val output = ByteArrayOutputStream(length.toInt())
                val buffer = ByteArray(1024)
                while (true) {
                    val n = input.read(buffer)
                    if (n == -1) break
                    if (n <= 0 || n > length - output.size()) return Result.Unconfirmed
                    output.write(buffer, 0, n)
                }
                output.toByteArray()
            }
            try {
                if (bytes.size.toLong() != length || bytes.any { it.toInt() !in 0..127 } || !current())
                    return Result.Unconfirmed
                val data = StrictCloudJson.parse(bytes)
                if (fields.any { (k,v) -> data[k] != v }) return Result.Unconfirmed
                val result = decode(data)
                return if (current()) result else Result.Unconfirmed
            } finally { bytes.fill(0) }
        } catch (_: Exception) {
            return Result.Unconfirmed
        } finally {
            body.fill(0)
            conn?.disconnect()
        }
    }

    companion object {
        private const val MAX_BYTES = 4096
        private fun approvedTarget(origin: String): URL {
            val uri = URI(origin)
            val host = uri.host ?: error("Invalid approved gateway origin")
            require(uri.scheme == "https" && uri.rawAuthority == host &&
                host.length in 3..253 && host.matches(Regex("[a-z0-9](?:[a-z0-9.-]*[a-z0-9])")) &&
                host.contains('.') && host.split('.').all { it.isNotEmpty() && it.length <= 63 &&
                    !it.startsWith('-') && !it.endsWith('-') } &&
                (uri.rawPath == "" || uri.rawPath == "/") && uri.rawQuery == null && uri.rawFragment == null)
            return URL("https://$host/v1/attendance/edit")
        }
        private fun uuid(value: Any?): UUID {
            require(value is String && value.matches(Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")))
            return UUID.fromString(value).also { require(it != UUID(0, 0)) }
        }
        private fun revision(value: Any?): Long {
            require(value is String && value.matches(Regex("0|[1-9][0-9]{0,18}")))
            return requireNotNull(value.toLongOrNull()).also { require(it in 0 until Long.MAX_VALUE) }
        }
        private fun currentStatus(value: Any?, rev: Long): UUID? =
            if (rev == 0L) { require(value == null); null } else uuid(value)
    }
}

/** Isolated, single-use receipt transport. A correlated reply is NOT a verified
 * durable receipt; the trusted composition must independently establish approved
 * channel and session evidence before handing it to the recovery coordinator.
 * Never sends an edit, fence, or retries. No default opener or production route.
 */
internal class AttendanceReceiptClient(
    approvedOrigin: String,
    private val session: AttendanceEditClient.Session,
    private val isCurrent: () -> Boolean,
    private val requireSigned: Boolean = false,
    private val open: ((URL) -> HttpsURLConnection)? = null
) {
    sealed interface Result {
        class Correlated internal constructor(bytes: ByteArray, signature: ByteArray? = null) : Result {
            private val snapshot = bytes.copyOf()
            private val proof = signature?.copyOf()
            fun responseBytes(): ByteArray = snapshot.copyOf()
            fun signatureBytes(): ByteArray? = proof?.copyOf()
            override fun toString() = "ReceiptReply(redacted)"
        }
        data object NotSent : Result
        data object Unconfirmed : Result
    }

    private val target: URL
    private val used = AtomicBoolean(false)
    init {
        val uri = URI(approvedOrigin)
        val host = uri.host ?: error("Invalid approved gateway origin")
        require(uri.scheme == "https" && uri.rawAuthority == host &&
            host.length in 3..253 && host.matches(Regex("[a-z0-9](?:[a-z0-9.-]*[a-z0-9])")) &&
            host.contains('.') && host.split('.').all { it.isNotEmpty() && it.length <= 63 &&
                !it.startsWith('-') && !it.endsWith('-') } &&
            (uri.rawPath == "" || uri.rawPath == "/") && uri.rawQuery == null && uri.rawFragment == null)
        target = URL("https://$host/v1/attendance/receipt")
    }
    private fun current() = try { isCurrent() } catch (_: Exception) { false }
    private fun canonicalUuid(value: Any?): UUID {
        require(value is String)
        val id = UUID.fromString(value)
        require(id != UUID(0,0) && id.toString() == value)
        return id
    }

    private fun requestFields(body: ByteArray): Map<String,Any?> {
        require(body.size in 1..4096 && body.all { it.toInt() in 0..127 } &&
            body.none { it.toInt() == 92 })
        val f = StrictCloudJson.parse(body)
        require(f.keys == setOf("protocol","action","request_id","session_id","organization_id",
            "actor_user_id","employee_id","official_date","operation_id","content_digest","expected_revision"))
        require(f.values.all { it is String && it.length in 1..256 && it.all { c -> c.code in 32..126 } })
        require(f["protocol"] == "attendance-receipt-v1" && f["action"] == "lookup")
        require(canonicalUuid(f["session_id"]) == session.sessionId &&
            canonicalUuid(f["organization_id"]) == session.organizationId &&
            canonicalUuid(f["actor_user_id"]) == session.actorId)
        canonicalUuid(f["request_id"])
        val employee = canonicalUuid(f["employee_id"])
        val day = LocalDate.parse(f["official_date"] as String)
        require(day.year in 1..9999 && day.toString() == f["official_date"])
        val revision = f["expected_revision"] as String
        val old = revision.toLongOrNull()
        require(old != null && old in 0 until Long.MAX_VALUE && old.toString() == revision)
        val digest = f["content_digest"] as String
        require(digest.matches(Regex("[0-9a-f]{64}")))
        val key = AttendanceSyncPreflight.Key(session.organizationId, employee, day)
        require(f["operation_id"] == AttendanceSyncPreflight.operationId(key, revision, digest))
        return f
    }

    /** Request must come from an existing recovery attempt. Never interpret an
     * error as non-commit. This isolated adapter intentionally returns no evidence flag.
     */
    fun lookup(request: ByteArray): Result {
        if (open == null || !current() || request.size !in 1..4096 ||
            !used.compareAndSet(false,true)) return Result.NotSent
        val body = request.copyOf()
        var conn: HttpsURLConnection? = null
        try {
            val fields = try { requestFields(body) } catch (_: Exception) { return Result.NotSent }
            if (!current()) return Result.NotSent
            val connection = requireNotNull(open)(target)
            conn = connection
            if (connection.url.toExternalForm() != target.toExternalForm()) return Result.NotSent
            connection.instanceFollowRedirects = false
            connection.connectTimeout = 10_000
            connection.readTimeout = 30_000
            connection.useCaches = false
            connection.requestMethod = "POST"
            connection.setRequestProperty("Authorization", "Bearer " + session.accessToken)
            connection.setRequestProperty("Content-Type", "application/json")
            connection.setRequestProperty("Accept", "application/json")
            connection.setRequestProperty("Cache-Control", "no-store")
            connection.setRequestProperty("Accept-Encoding", "identity")
            connection.doOutput = true
            connection.setFixedLengthStreamingMode(body.size)
            if (!current()) return Result.NotSent
            connection.outputStream.use { it.write(body) }
            if (connection.responseCode != 200 ||
                !connection.contentType.orEmpty().equals("application/json",ignoreCase=true) ||
                (!connection.contentEncoding.isNullOrBlank() &&
                    !connection.contentEncoding.equals("identity",ignoreCase=true))) return Result.Unconfirmed
            val length = connection.contentLengthLong
            if (length !in 1L..4096L) return Result.Unconfirmed
            val bytes = connection.inputStream.use { input ->
                val output = ByteArrayOutputStream(length.toInt())
                val buffer = ByteArray(1024)
                while (true) {
                    val n = input.read(buffer)
                    if (n == -1) break
                    if (n <= 0 || n > length-output.size()) return Result.Unconfirmed
                    output.write(buffer,0,n)
                }
                output.toByteArray()
            }
            try {
                if (bytes.size.toLong()!=length || bytes.any { it.toInt() !in 0..127 || it.toInt()==92 } ||
                    !current()) return Result.Unconfirmed
                val expected = fields + mapOf("result" to "committed",
                    "revision" to ((fields["expected_revision"] as String).toLong()+1).toString())
                if (!requireSigned) {
                    if (StrictCloudJson.parse(bytes)!=expected || !current()) return Result.Unconfirmed
                    return Result.Correlated(bytes)
                }
                val envelope = StrictCloudJson.parse(bytes)
                if (envelope.keys != setOf("protocol","receipt","signature") ||
                    envelope["protocol"] != "attendance-receipt-attestation-v1") return Result.Unconfirmed
                fun decode(value: Any?, max: Int): ByteArray {
                    require(value is String && value.length in 4..((max+2)/3*4))
                    val decoded = java.util.Base64.getDecoder().decode(value)
                    require(decoded.size in 1..max &&
                        java.util.Base64.getEncoder().encodeToString(decoded) == value)
                    return decoded
                }
                val raw = decode(envelope["receipt"],4096)
                val proof = decode(envelope["signature"],384)
                try {
                    if (proof.size!=384 || raw.any { it.toInt() !in 0..127 || it.toInt()==92 } ||
                        StrictCloudJson.parse(raw)!=expected || !current()) return Result.Unconfirmed
                    // Transport checks correlation and framing, not cryptographic trust.
                    return Result.Correlated(raw,proof)
                } finally { raw.fill(0); proof.fill(0) }
            } finally { bytes.fill(0) }
        } catch (_: Exception) {
            return Result.Unconfirmed
        } finally {
            body.fill(0)
            try { conn?.disconnect() } catch (_: Exception) { /* never log private details */ }
        }
    }
}
