package com.altamam.app.security

import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.util.UUID

/** Strict, bounded parsing for the disconnected auth adapter. No authorization or persistence. */
internal object CloudSessionPreflight {
    class Candidate internal constructor(
        val userId: UUID, val email: String, val accessToken: String, val refreshToken: String,
        val expiresAtElapsedMs: Long, private val startedMs: Long
    ) {
        fun usableAt(elapsedMs: Long): Boolean = elapsedMs >= startedMs && elapsedMs < expiresAtElapsedMs
        override fun toString() = "CloudSessionCandidate(redacted)"
    }

    private val jwt = Regex("[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+")
    private val uuid = Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")

    /** Use monotonic request-start time, not wall time or unverified JWT claims. */
    fun parseSession(json: ByteArray, expectedEmail: String, startedMs: Long, receivedMs: Long,
                     expectedId: UUID? = null): Candidate? = try {
        require(startedMs >= 0 && receivedMs >= startedMs)
        val root = StrictCloudJson.parse(json)
        val access = root["access_token"] as? String ?: error("Invalid response")
        val refresh = root["refresh_token"] as? String ?: error("Invalid response")
        val seconds = (root["expires_in"] as? StrictCloudJson.Number)?.raw?.toLongOrNull() ?: error("Invalid response")
        require(access.length in 5..16384 && jwt.matches(access))
        require(refresh.length in 1..16384 && refresh.all { it.code in 33..126 })
        require((root["token_type"] as? String)?.equals("bearer", ignoreCase = true) == true)
        require(seconds in 1..86400 && startedMs <= Long.MAX_VALUE - seconds * 1000)
        val expires = startedMs + seconds * 1000
        require(receivedMs < expires)
        val user = root["user"] as? Map<*, *> ?: error("Invalid response")
        val id = identity(user, expectedEmail)
        require(expectedId == null || id == expectedId)
        Candidate(id, expectedEmail, access, refresh, expires, startedMs)
    } catch (_: Exception) { null }

    /** Match the authenticated /user response, never metadata roles or claims in the token. */
    fun matchesCurrentUser(json: ByteArray, candidate: Candidate): Boolean = try {
        identity(StrictCloudJson.parse(json), candidate.email) == candidate.userId
    } catch (_: Exception) { false }

    enum class MembershipRole { SUPER_ADMIN, ADMIN, SUPERVISOR }

    /** Exact, single-row observation from the RLS-protected query; not local authorization. */
    fun parseMembership(json: ByteArray, organizationId: UUID, userId: UUID): MembershipRole? = try {
        require(organizationId != UUID(0, 0) && userId != UUID(0, 0))
        val row = StrictCloudJson.parseArray(json).single() as? Map<*, *> ?: error("Invalid membership")
        require(row.keys == setOf("organization_id", "user_id", "role", "active"))
        require(row["organization_id"] == organizationId.toString() &&
            row["user_id"] == userId.toString() && row["active"] == true)
        when (row["role"]) {
            "super_admin" -> MembershipRole.SUPER_ADMIN
            "admin" -> MembershipRole.ADMIN
            "supervisor" -> MembershipRole.SUPERVISOR
            else -> error("Invalid membership")
        }
    } catch (_: Exception) { null }

    /** A strictly matched identity row or an empty RLS result. Null means malformed, never denied. */
    fun parseEmployeeVisibility(json: ByteArray, organizationId: UUID, employeeId: UUID): Boolean? = try {
        require(organizationId != UUID(0, 0) && employeeId != UUID(0, 0))
        val rows = StrictCloudJson.parseArray(json)
        if (rows.isEmpty()) false else {
            val row = rows.single() as? Map<*, *> ?: error("Invalid employee")
            require(row.keys == setOf("organization_id", "id"))
            require(row["organization_id"] == organizationId.toString() && row["id"] == employeeId.toString())
            true
        }
    } catch (_: Exception) { null }

    internal data class RosterEmployee(val id: UUID, val employeeCode: String, val fullName: String,
                                       val rank: String, val shiftId: UUID) {
        override fun toString() = "RosterEmployee(redacted)"
    }

    /** Strictly reject overflow, duplicate identities, cross-organization rows and malformed fields. */
    fun parseActiveRoster(json: ByteArray, organizationId: UUID): List<RosterEmployee>? = try {
        require(organizationId != UUID(0, 0))
        val rows = StrictCloudJson.parseArray(json, maxBytes = 256 * 1024)
        require(rows.size <= 200)
        val ids = mutableSetOf<UUID>()
        val codes = mutableSetOf<String>()
        rows.map { raw ->
            val row = raw as? Map<*, *> ?: error("Invalid roster")
            require(row.keys == setOf("organization_id", "id", "employee_code", "full_name", "rank", "shift_id", "active"))
            require(row["organization_id"] == organizationId.toString() && row["active"] == true)
            fun identifier(key: String): UUID {
                val value = row[key] as? String ?: error("Invalid roster ID")
                require(uuid.matches(value))
                return UUID.fromString(value).also { require(it != UUID(0, 0)) }
            }
            fun field(key: String, max: Int, nonBlank: Boolean): String {
                val value = row[key] as? String ?: error("Invalid roster text")
                require(value.length <= max && (!nonBlank || value.isNotBlank()) &&
                    value.none { it.isISOControl() })
                return value
            }
            val id = identifier("id")
            val code = field("employee_code", 256, true)
            require(ids.add(id) && codes.add(code))
            RosterEmployee(id, code, field("full_name", 600, true), field("rank", 600, false), identifier("shift_id"))
        }
    } catch (_: Exception) { null }

    internal data class DailyStatus(val id: UUID, val name: String, val symbol: String,
                                    val colorHex: String, val archived: Boolean) {
        override fun toString() = "DailyStatus(redacted)"
    }
    internal data class DailyAttendance(val employeeId: UUID, val statusId: UUID, val revision: Long) {
        override fun toString() = "DailyAttendance(redacted)"
    }
    private fun dailyId(value: Any?): UUID {
        require(value is String && uuid.matches(value))
        return UUID.fromString(value).also { require(it != UUID(0, 0)) }
    }
    private fun dailyText(value: Any?, max: Int): String {
        require(value is String && value.isNotBlank() && value.length <= max && value.none { it.isISOControl() })
        return value
    }
    private fun dailyRows(json: ByteArray, organizationId: UUID, keys: Set<String>): List<Map<*, *>> {
        require(organizationId != UUID(0, 0))
        val rows = StrictCloudJson.parseArray(json, maxBytes = 256 * 1024)
        require(rows.size <= 200)
        return rows.map {
            val row = it as? Map<*, *> ?: error("Invalid daily row")
            require(row.keys == keys && row["organization_id"] == organizationId.toString())
            row
        }
    }
    fun parseDailyStatuses(json: ByteArray, organizationId: UUID): List<DailyStatus>? = try {
        val ids = mutableSetOf<UUID>()
        dailyRows(json, organizationId, setOf("organization_id", "id", "name", "symbol", "color_hex", "archived")).map { row ->
            val id = dailyId(row["id"])
            require(ids.add(id))
            val color = row["color_hex"] as? String ?: error("Invalid status color")
            require(color.matches(Regex("#[0-9A-Fa-f]{6}")))
            DailyStatus(id, dailyText(row["name"], 600), dailyText(row["symbol"], 128), color,
                row["archived"] as? Boolean ?: error("Invalid archive flag"))
        }
    } catch (_: Exception) { null }

    fun parseDailyAttendance(json: ByteArray, organizationId: UUID, day: java.time.LocalDate): List<DailyAttendance>? = try {
        require(day.year in 1..9999)
        val ids = mutableSetOf<UUID>()
        dailyRows(json, organizationId, setOf("organization_id", "employee_id", "official_date", "status_id", "revision")).map { row ->
            require(row["official_date"] == day.toString())
            val employee = dailyId(row["employee_id"])
            require(ids.add(employee))
            val revision = (row["revision"] as? StrictCloudJson.Number)?.raw?.toLongOrNull() ?: error("Invalid revision")
            require(revision > 0)
            DailyAttendance(employee, dailyId(row["status_id"]), revision)
        }
    } catch (_: Exception) { null }

    private fun identity(user: Map<*, *>, email: String): UUID {
        val id = user["id"] as? String ?: error("Invalid response")
        require(uuid.matches(id) && user["email"] == email)
        // Auth's top-level account attributes only, never user_metadata or app role claims.
        // This pilot accepts permanent accounts in the authenticated audience only.
        require(user["is_anonymous"] == false && user["role"] == "authenticated" && user["aud"] == "authenticated")
        require(email == CloudProvisioningPolicy.candidateEmail(email.substringBefore('@')))
        return UUID.fromString(id).also { require(it != UUID(0, 0)) }
    }
}

/** Memory-only single-flight refresh guard. Clearing invalidates pending replies.
 * A failed/ambiguous rotation discards the candidate; no automatic token replay.
 * The caller must still authenticate with /user and enforce server-side permissions.
 */
internal class CloudRefreshGuard {
    class Ticket internal constructor(internal val previous: CloudSessionPreflight.Candidate) {
        override fun toString() = "CloudRefreshTicket(redacted)"
    }
    private var current: CloudSessionPreflight.Candidate? = null
    private var pending: Ticket? = null
    @Synchronized fun replace(candidate: CloudSessionPreflight.Candidate?) {
        pending = null
        current = candidate
    }
    @Synchronized fun begin(): Ticket? {
        if (pending != null) return null
        return current?.let { Ticket(it).also { ticket -> pending = ticket } }
    }
    @Synchronized fun complete(ticket: Ticket, candidate: CloudSessionPreflight.Candidate?, elapsedMs: Long): Boolean {
        if (pending !== ticket) return false
        pending = null
        current = candidate?.takeIf {
            it.userId == ticket.previous.userId && it.email == ticket.previous.email && it.usableAt(elapsedMs)
        }
        return current != null
    }
    @Synchronized fun snapshot(elapsedMs: Long): CloudSessionPreflight.Candidate? =
        if (pending != null) null else current?.takeIf { it.usableAt(elapsedMs) }
}

/** JSON grammar subset for auth objects, including unknown nested metadata. Reject duplicate keys,
 * malformed UTF-8, trailing input and excessive nesting; no coercion of numbers or strings.
 */
internal class StrictCloudJson private constructor(private val text: String) {
    class Number(val raw: String)
    private var i = 0
    private fun bad(): Nothing = throw IllegalArgumentException("Invalid auth JSON")
    private fun ws() { while (i < text.length && text[i] in " \t\r\n") i++ }
    private fun take(c: Char): Boolean { ws(); return if (i < text.length && text[i] == c) { i++; true } else false }
    private fun need(c: Char) { if (!take(c)) bad() }
    private fun string(): String {
        need('"')
        val out = StringBuilder()
        while (i < text.length) {
            val c = text[i++]
            when {
                c == '"' -> return out.toString().also { value ->
                    var j = 0
                    while (j < value.length) {
                        val ch = value[j++]
                        if (Character.isHighSurrogate(ch)) {
                            if (j == value.length || !Character.isLowSurrogate(value[j++])) bad()
                        } else if (Character.isLowSurrogate(ch)) bad()
                    }
                }
                c == '\\' -> {
                    if (i >= text.length) bad()
                    out.append(when (val e = text[i++]) {
                        '"', '\\', '/' -> e
                        'b' -> '\b'; 'f' -> '\u000c'; 'n' -> '\n'; 'r' -> '\r'; 't' -> '\t'
                        'u' -> {
                            if (i + 4 > text.length) bad()
                            val hex = text.substring(i, i + 4)
                            if (!hex.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) bad()
                            i += 4; hex.toInt(16).toChar()
                        }
                        else -> bad()
                    })
                }
                c.code < 32 -> bad()
                else -> out.append(c)
            }
        }
        bad()
    }
    private fun value(depth: Int): Any? {
        if (depth > 32) bad()
        ws()
        return when (text.getOrNull(i)) {
            '{' -> obj(depth)
            '[' -> {
                need('[')
                val list = mutableListOf<Any?>()
                if (!take(']')) { do { list.add(value(depth + 1)) } while (take(',')); need(']') }
                list
            }
            '"' -> string()
            't' -> literal("true", true)
            'f' -> literal("false", false)
            'n' -> literal("null", null)
            '-', in '0'..'9' -> number()
            else -> bad()
        }
    }
    private fun literal(word: String, result: Any?): Any? {
        if (!text.startsWith(word, i)) bad()
        i += word.length; return result
    }
    private fun number(): Number {
        val start = i
        if (text.getOrNull(i) == '-') i++
        if (text.getOrNull(i) == '0') i++ else digits()
        if (text.getOrNull(i) == '.') { i++; digits() }
        if (text.getOrNull(i) in listOf('e', 'E')) {
            i++; if (text.getOrNull(i) in listOf('+', '-')) i++; digits()
        }
        return Number(text.substring(start, i))
    }
    private fun digits() {
        val start = i
        while (i < text.length && text[i] in '0'..'9') i++
        if (i == start) bad()
    }
    private fun obj(depth: Int): Map<String, Any?> {
        need('{'); val map = mutableMapOf<String, Any?>()
        if (!take('}')) {
            do {
                val key = string(); if (map.containsKey(key)) bad()
                need(':'); map[key] = value(depth + 1)
            } while (take(','))
            need('}')
        }
        return map
    }
    companion object {
        private fun parser(bytes: ByteArray): StrictCloudJson {
            require(bytes.size in 1..256 * 1024)
            val text = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
            return StrictCloudJson(text)
        }
        fun parse(bytes: ByteArray): Map<String, Any?> {
            val parser = parser(bytes)
            val result = parser.obj(0); parser.ws()
            if (parser.i != parser.text.length) parser.bad()
            return result
        }
        fun parseArray(bytes: ByteArray, maxBytes: Int = 8192): List<*> {
            require(maxBytes in 1..256 * 1024 && bytes.size <= maxBytes)
            val parser = parser(bytes)
            val result = parser.value(0) as? List<*> ?: parser.bad()
            parser.ws()
            if (parser.i != parser.text.length) parser.bad()
            return result
        }
    }
}
