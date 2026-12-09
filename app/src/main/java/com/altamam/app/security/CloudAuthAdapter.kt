package com.altamam.app.security

import java.util.UUID

/** Disconnected worker-thread auth coordinator. No database writes, UI activation or token storage.
 * A server-confirmed identity is not an authorization decision; membership/session checks remain server-side.
 */
internal class CloudAuthAdapter(
    private val config: CloudServerConfig.HostedConfig,
    private val elapsedMs: () -> Long,
    private val send: (CloudServerConfig.AuthRequest, ByteArray?) -> CloudAuthTransport.Result =
        CloudAuthTransport()::execute
) {
    enum class Failure { BUSY, INVALID_INPUT, NO_SESSION, TRANSPORT, INVALID_RESPONSE, IDENTITY_MISMATCH, EXPIRED, CANCELLED, MEMBERSHIP_REJECTED, SCOPE_REJECTED }
    sealed interface Result {
        data class Confirmed(val userId: UUID) : Result
        /** Point-in-time server observation, never permission for a subsequent operation. */
        data class MembershipObserved(val organizationId: UUID, val userId: UUID,
                                      val role: CloudSessionPreflight.MembershipRole) : Result
        /** Point-in-time match of the reviewed synthetic RLS fixture only. */
        data class EmployeeScopeObserved(val organizationId: UUID, val userId: UUID,
                                         val role: CloudSessionPreflight.MembershipRole) : Result
        data class RosterObserved(val organizationId: UUID, val userId: UUID,
                                  val role: CloudSessionPreflight.MembershipRole,
                                  val employees: List<CloudSessionPreflight.RosterEmployee>) : Result {
            override fun toString() = "RosterObserved(redacted)"
        }
        data class DailyBoardObserved(val organizationId: UUID, val userId: UUID,
                                      val role: CloudSessionPreflight.MembershipRole, val day: java.time.LocalDate,
                                      val employees: List<CloudSessionPreflight.RosterEmployee>,
                                      val statuses: List<CloudSessionPreflight.DailyStatus>,
                                      val attendance: List<CloudSessionPreflight.DailyAttendance>) : Result {
            override fun toString() = "DailyBoardObserved(redacted)"
        }
        data object RemoteLogoutAccepted : Result
        data class Rejected(val reason: Failure, val transport: CloudAuthTransport.Failure? = null, val status: Int? = null) : Result
    }
    private class Ticket(val previous: CloudSessionPreflight.Candidate?, val verifiedAt: Long?,
                         val organizationId: UUID?) { var cancelled = false }
    private var activeOrganizationId: UUID? = null
    private var activeVerifiedAt: Long? = null
    private var active: CloudSessionPreflight.Candidate? = null
    private var pending: Ticket? = null

    @Synchronized private fun begin(): Ticket? {
        if (pending != null) return null
        return Ticket(active, activeVerifiedAt, activeOrganizationId).also {
            pending = it; active = null; activeVerifiedAt = null; activeOrganizationId = null
        }
    }
    @Synchronized private fun finish(ticket: Ticket, next: CloudSessionPreflight.Candidate?, result: Result,
                                     verifiedAt: Long? = null, organizationId: UUID? = ticket.organizationId): Result {
        check(pending === ticket)
        pending = null
        if (ticket.cancelled) return Result.Rejected(Failure.CANCELLED)
        if (next != null) {
            val now = elapsedMs()
            if (verifiedAt == null || now < verifiedAt || !next.usableAt(now)) return Result.Rejected(Failure.EXPIRED)
            activeVerifiedAt = now
            activeOrganizationId = organizationId
        }
        active = next
        return result
    }
    @Synchronized private fun cancelled(ticket: Ticket): Boolean = pending !== ticket || ticket.cancelled

    /** Immediately invalidate local state, including any in-flight reply. No remote revocation claim. */
    @Synchronized fun clear() { active = null; activeVerifiedAt = null; activeOrganizationId = null; pending?.cancelled = true }
    /** Cached identity for diagnostics only. Never use it to authorize a cloud operation. */
    @Synchronized fun confirmedUser(): UUID? {
        val now = elapsedMs()
        val verified = activeVerifiedAt ?: return null
        if (now < verified) { clear(); return null }
        return active?.takeIf { it.usableAt(now) }?.userId
    }

    /** Fresh identity check before future gateway use. No refresh, retries or token exposure.
     * For organization sign-in, also re-observe the same membership under this ticket.
     * The gateway must still validate live session and operation permissions server-side.
     */
    fun revalidate(): Result {
        val ticket = begin() ?: return Result.Rejected(Failure.BUSY)
        ticket.organizationId?.let { return readMembershipInternal(ticket, it) }
        val old = ticket.previous ?: return finish(ticket, null, Result.Rejected(Failure.NO_SESSION))
        val start = elapsedMs()
        if (ticket.verifiedAt == null || start < ticket.verifiedAt || !old.usableAt(start)) {
            return finish(ticket, null, Result.Rejected(Failure.EXPIRED))
        }
        var verifiedAt: Long? = null
        val result = try {
            val request = requireNotNull(config.authRequest(CloudServerConfig.AuthRoute.CURRENT_USER, old.accessToken))
            if (cancelled(ticket)) Result.Rejected(Failure.CANCELLED)
            else when (val reply = send(request, null)) {
                is CloudAuthTransport.Result.Rejected -> rejected(reply)
                is CloudAuthTransport.Result.Reply -> {
                    val matches = try { reply.status == 200 && CloudSessionPreflight.matchesCurrentUser(reply.json, old) }
                        finally { reply.json.fill(0) }
                    val received = elapsedMs()
                    if (!matches) Result.Rejected(Failure.IDENTITY_MISMATCH)
                    else if (received < start || !old.usableAt(received)) Result.Rejected(Failure.EXPIRED)
                    else { verifiedAt = received; Result.Confirmed(old.userId) }
                }
            }
        } catch (_: Exception) { Result.Rejected(Failure.INVALID_RESPONSE) }
        return finish(ticket, old.takeIf { result is Result.Confirmed }, result, verifiedAt)
    }

    /** Fixed read-only RLS membership observation after a fresh identity check.
     * Keep the existing single-flight gate through both requests; never expose a token.
     * No local role fallback, refresh, write, persistence or UI activation.
     */
    fun readMembership(organizationId: UUID): Result {
        if (organizationId == UUID(0, 0)) return Result.Rejected(Failure.INVALID_INPUT)
        val ticket = begin() ?: return Result.Rejected(Failure.BUSY)
        if (ticket.organizationId != null && ticket.organizationId != organizationId)
            return finish(ticket, null, Result.Rejected(Failure.MEMBERSHIP_REJECTED))
        return readMembershipInternal(ticket, organizationId)
    }

    internal class EmployeeScopeFixture(
        val organizationId: UUID, val allowedEmployeeId: UUID, val restrictedEmployeeId: UUID,
        val foreignOrganizationId: UUID, val foreignEmployeeId: UUID,
        val expectedRole: CloudSessionPreflight.MembershipRole
    ) {
        fun valid(): Boolean {
            val ids = listOf(organizationId, allowedEmployeeId, restrictedEmployeeId, foreignOrganizationId, foreignEmployeeId)
            return ids.none { it == UUID(0, 0) } && ids.distinct().size == ids.size
        }
        override fun toString() = "EmployeeScopeFixture(redacted)"
    }

    /** Explicit read-only acceptance of known existing synthetic rows, never a grant or local authorization. */
    fun verifyEmployeeScope(fixture: EmployeeScopeFixture): Result {
        if (!fixture.valid()) return Result.Rejected(Failure.INVALID_INPUT)
        val ticket = begin() ?: return Result.Rejected(Failure.BUSY)
        if (ticket.previous == null) return finish(ticket, null, Result.Rejected(Failure.NO_SESSION))
        if (ticket.organizationId != fixture.organizationId)
            return finish(ticket, null, Result.Rejected(Failure.MEMBERSHIP_REJECTED))
        return readMembershipInternal(ticket, fixture.organizationId, fixture)
    }

    private fun observeScope(ticket: Ticket, old: CloudSessionPreflight.Candidate,
                             fixture: EmployeeScopeFixture, role: CloudSessionPreflight.MembershipRole,
                             start: Long): Pair<Result, Long?> {
        if (role != fixture.expectedRole) return Result.Rejected(Failure.SCOPE_REJECTED) to null
        var previous = start
        val rows = listOf(
            Triple(fixture.organizationId, fixture.allowedEmployeeId, true),
            Triple(fixture.organizationId, fixture.restrictedEmployeeId,
                role != CloudSessionPreflight.MembershipRole.SUPERVISOR),
            Triple(fixture.foreignOrganizationId, fixture.foreignEmployeeId, false)
        )
        for ((org, employee, expected) in rows) {
            if (cancelled(ticket)) return Result.Rejected(Failure.CANCELLED) to null
            val before = elapsedMs()
            if (before < previous || !old.usableAt(before)) return Result.Rejected(Failure.EXPIRED) to null
            when (val reply = send(requireNotNull(config.employeeIdentityRequest(org, employee, old.accessToken)), null)) {
                is CloudAuthTransport.Result.Rejected -> return rejected(reply) to null
                is CloudAuthTransport.Result.Reply -> {
                    val visible = try {
                        if (reply.status == 200) CloudSessionPreflight.parseEmployeeVisibility(reply.json, org, employee)
                        else null
                    } finally { reply.json.fill(0) }
                    val received = elapsedMs()
                    if (received < before || !old.usableAt(received)) return Result.Rejected(Failure.EXPIRED) to null
                    if (visible != expected) return Result.Rejected(Failure.SCOPE_REJECTED) to null
                    previous = received
                }
            }
        }
        if (cancelled(ticket)) return Result.Rejected(Failure.CANCELLED) to null
        val before = elapsedMs()
        if (before < previous || !old.usableAt(before)) return Result.Rejected(Failure.EXPIRED) to null
        // Recheck the bound membership after the observations; not a transaction-wide snapshot.
        when (val reply = send(requireNotNull(config.membershipRequest(fixture.organizationId, old.userId, old.accessToken)), null)) {
            is CloudAuthTransport.Result.Rejected -> return rejected(reply) to null
            is CloudAuthTransport.Result.Reply -> {
                val observed = try {
                    if (reply.status == 200)
                        CloudSessionPreflight.parseMembership(reply.json, fixture.organizationId, old.userId)
                    else null
                } finally { reply.json.fill(0) }
                val received = elapsedMs()
                if (received < before || !old.usableAt(received)) return Result.Rejected(Failure.EXPIRED) to null
                if (observed != role) return Result.Rejected(Failure.SCOPE_REJECTED) to null
                return Result.EmployeeScopeObserved(fixture.organizationId, old.userId, role) to received
            }
        }
    }

    /** Organization-bound active roster under the existing single-flight membership ticket. */
    fun readActiveRoster(organizationId: UUID, expectedRole: CloudSessionPreflight.MembershipRole): Result =
        readRosterOrDaily(organizationId, expectedRole, null)

    fun readDailyBoard(organizationId: UUID, expectedRole: CloudSessionPreflight.MembershipRole,
                       day: java.time.LocalDate): Result {
        if (day.year !in 1..9999) return Result.Rejected(Failure.INVALID_INPUT)
        return readRosterOrDaily(organizationId, expectedRole, day)
    }

    private fun readRosterOrDaily(organizationId: UUID, expectedRole: CloudSessionPreflight.MembershipRole,
                                  day: java.time.LocalDate?): Result {
        if (organizationId == UUID(0, 0)) return Result.Rejected(Failure.INVALID_INPUT)
        val ticket = begin() ?: return Result.Rejected(Failure.BUSY)
        if (ticket.previous == null) return finish(ticket, null, Result.Rejected(Failure.NO_SESSION))
        if (ticket.organizationId != organizationId)
            return finish(ticket, null, Result.Rejected(Failure.MEMBERSHIP_REJECTED))
        return readMembershipInternal(ticket, organizationId, rosterRole = expectedRole, day = day)
    }

    private fun observeRoster(ticket: Ticket, old: CloudSessionPreflight.Candidate, organizationId: UUID,
                              role: CloudSessionPreflight.MembershipRole,
                              start: Long, day: java.time.LocalDate?): Pair<Result, Long?> {
        if (cancelled(ticket)) return Result.Rejected(Failure.CANCELLED) to null
        val before = elapsedMs()
        if (before < start || !old.usableAt(before)) return Result.Rejected(Failure.EXPIRED) to null
        val rows = when (val reply = send(requireNotNull(config.activeRosterRequest(organizationId, old.accessToken)), null)) {
            is CloudAuthTransport.Result.Rejected -> return rejected(reply) to null
            is CloudAuthTransport.Result.Reply -> try {
                if (reply.status == 200) CloudSessionPreflight.parseActiveRoster(reply.json, organizationId) else null
            } finally { reply.json.fill(0) }
        } ?: return Result.Rejected(Failure.INVALID_RESPONSE) to null
        var readAt = elapsedMs()
        if (readAt < before || !old.usableAt(readAt)) return Result.Rejected(Failure.EXPIRED) to null
        if (cancelled(ticket)) return Result.Rejected(Failure.CANCELLED) to null
        var statuses = emptyList<CloudSessionPreflight.DailyStatus>()
        var attendance = emptyList<CloudSessionPreflight.DailyAttendance>()
        if (day != null) {
            statuses = when (val reply = send(requireNotNull(config.dailyRequest(organizationId, null, old.accessToken)), null)) {
                is CloudAuthTransport.Result.Rejected -> return rejected(reply) to null
                is CloudAuthTransport.Result.Reply -> try {
                    if (reply.status == 200) CloudSessionPreflight.parseDailyStatuses(reply.json, organizationId) else null
                } finally { reply.json.fill(0) }
            } ?: return Result.Rejected(Failure.INVALID_RESPONSE) to null
            val catalogAt = elapsedMs()
            if (catalogAt < readAt || !old.usableAt(catalogAt)) return Result.Rejected(Failure.EXPIRED) to null
            if (cancelled(ticket)) return Result.Rejected(Failure.CANCELLED) to null
            attendance = when (val reply = send(requireNotNull(config.dailyRequest(organizationId, day, old.accessToken)), null)) {
                is CloudAuthTransport.Result.Rejected -> return rejected(reply) to null
                is CloudAuthTransport.Result.Reply -> try {
                    if (reply.status == 200) CloudSessionPreflight.parseDailyAttendance(reply.json, organizationId, day) else null
                } finally { reply.json.fill(0) }
            } ?: return Result.Rejected(Failure.INVALID_RESPONSE) to null
            readAt = elapsedMs()
            if (readAt < catalogAt || !old.usableAt(readAt)) return Result.Rejected(Failure.EXPIRED) to null
            val employeeIds = rows.map { it.id }.toSet()
            val statusIds = statuses.map { it.id }.toSet()
            if (attendance.any { it.employeeId !in employeeIds || it.statusId !in statusIds })
                return Result.Rejected(Failure.SCOPE_REJECTED) to null
        }
        if (cancelled(ticket)) return Result.Rejected(Failure.CANCELLED) to null
        when (val reply = send(requireNotNull(config.membershipRequest(organizationId, old.userId, old.accessToken)), null)) {
            is CloudAuthTransport.Result.Rejected -> return rejected(reply) to null
            is CloudAuthTransport.Result.Reply -> {
                val observed = try {
                    if (reply.status == 200) CloudSessionPreflight.parseMembership(reply.json, organizationId, old.userId) else null
                } finally { reply.json.fill(0) }
                val received = elapsedMs()
                if (received < readAt || !old.usableAt(received)) return Result.Rejected(Failure.EXPIRED) to null
                if (observed != role) return Result.Rejected(Failure.MEMBERSHIP_REJECTED) to null
                return (if (day == null) Result.RosterObserved(organizationId, old.userId, role, rows.toList())
                    else Result.DailyBoardObserved(organizationId, old.userId, role, day, rows.toList(),
                        statuses.toList(), attendance.toList())) to received
            }
        }
    }

    private fun readMembershipInternal(ticket: Ticket, organizationId: UUID,
                                       fixture: EmployeeScopeFixture? = null,
                                       rosterRole: CloudSessionPreflight.MembershipRole? = null,
                                       day: java.time.LocalDate? = null): Result {
        val old = ticket.previous ?: return finish(ticket, null, Result.Rejected(Failure.NO_SESSION))
        val start = elapsedMs()
        if (ticket.verifiedAt == null || start < ticket.verifiedAt || !old.usableAt(start)) {
            return finish(ticket, null, Result.Rejected(Failure.EXPIRED))
        }
        var verifiedAt: Long? = null
        val result = try {
            if (cancelled(ticket)) Result.Rejected(Failure.CANCELLED)
            else when (val user = send(requireNotNull(config.authRequest(
                CloudServerConfig.AuthRoute.CURRENT_USER, old.accessToken)), null)) {
                is CloudAuthTransport.Result.Rejected -> rejected(user)
                is CloudAuthTransport.Result.Reply -> {
                    val matches = try {
                        user.status == 200 && CloudSessionPreflight.matchesCurrentUser(user.json, old)
                    } finally { user.json.fill(0) }
                    val identityAt = elapsedMs()
                    if (!matches) Result.Rejected(Failure.IDENTITY_MISMATCH)
                    else if (identityAt < start || !old.usableAt(identityAt)) Result.Rejected(Failure.EXPIRED)
                    else if (cancelled(ticket)) Result.Rejected(Failure.CANCELLED)
                    else when (val membership = send(requireNotNull(config.membershipRequest(
                        organizationId, old.userId, old.accessToken)), null)) {
                        is CloudAuthTransport.Result.Rejected -> rejected(membership)
                        is CloudAuthTransport.Result.Reply -> {
                            val role = try {
                                if (membership.status == 200)
                                    CloudSessionPreflight.parseMembership(membership.json, organizationId, old.userId)
                                else null
                            } finally { membership.json.fill(0) }
                            val received = elapsedMs()
                            if (received < identityAt || !old.usableAt(received)) Result.Rejected(Failure.EXPIRED)
                            else if (role == null) Result.Rejected(Failure.MEMBERSHIP_REJECTED)
                            else if (fixture != null) {
                                val (observation, timestamp) = observeScope(ticket, old, fixture, role, received)
                                verifiedAt = timestamp
                                observation
                            } else if (rosterRole != null) {
                                if (role != rosterRole) Result.Rejected(Failure.MEMBERSHIP_REJECTED)
                                else {
                                    val (observation, timestamp) = observeRoster(ticket, old, organizationId, role, received, day)
                                    verifiedAt = timestamp
                                    observation
                                }
                            } else {
                                verifiedAt = received
                                Result.MembershipObserved(organizationId, old.userId, role)
                            }
                        }
                    }
                }
            }
        } catch (_: Exception) { Result.Rejected(Failure.INVALID_RESPONSE) }
        return finish(ticket, old.takeIf { result is Result.MembershipObserved || result is Result.EmployeeScopeObserved || result is Result.RosterObserved || result is Result.DailyBoardObserved }, result, verifiedAt)
    }

    fun login(username: String, password: String): Result =
        loginInternal(username, password, null)

    /** Future organization sign-in entry: do not publish identity until the membership
     * observation also succeeds under the same single-flight ticket. No UI activation.
     */
    fun loginForOrganization(username: String, password: String, organizationId: UUID): Result {
        if (organizationId == UUID(0, 0)) return Result.Rejected(Failure.INVALID_INPUT)
        return loginInternal(username, password, organizationId)
    }

    private fun loginInternal(username: String, password: String, organizationId: UUID?): Result {
        val email = CloudProvisioningPolicy.candidateEmail(username) ?: return Result.Rejected(Failure.INVALID_INPUT)
        if (password.isEmpty() || password.length > SecurityUtils.MAX_PASSWORD_LENGTH) return Result.Rejected(Failure.INVALID_INPUT)
        val body = jsonBody("email" to email, "password" to password) ?: return Result.Rejected(Failure.INVALID_INPUT)
        val ticket = begin() ?: run { body.fill(0); return Result.Rejected(Failure.BUSY) }
        return authenticate(ticket, CloudServerConfig.AuthRoute.PASSWORD, body, email, null, organizationId)
    }
    /** Renew the same identity and, for an organization sign-in, the same membership.
     * No intermediate session or old-role fallback; a failed rotation discards local state.
     */
    fun refresh(): Result {
        val ticket = begin() ?: return Result.Rejected(Failure.BUSY)
        val old = ticket.previous ?: return finish(ticket, null, Result.Rejected(Failure.NO_SESSION))
        if (ticket.verifiedAt == null || elapsedMs() < ticket.verifiedAt) return finish(ticket, null, Result.Rejected(Failure.EXPIRED))
        val body = jsonBody("refresh_token" to old.refreshToken)
            ?: return finish(ticket, null, Result.Rejected(Failure.INVALID_INPUT))
        return authenticate(ticket, CloudServerConfig.AuthRoute.REFRESH, body, old.email, old.userId, ticket.organizationId)
    }
    /** Local invalidation always precedes network I/O. A failed request does not restore the session.
     * An accepted logout revokes refresh capability for this session, not every issued access token.
     */
    fun logout(): Result {
        val ticket = synchronized(this) {
            if (pending != null) {
                clear()
                return Result.Rejected(Failure.BUSY)
            }
            begin() ?: error("Unexpected pending operation")
        }
        val old = ticket.previous ?: return finish(ticket, null, Result.Rejected(Failure.NO_SESSION))
        val now = elapsedMs()
        if (ticket.verifiedAt == null || now < ticket.verifiedAt || !old.usableAt(now)) return finish(ticket, null, Result.Rejected(Failure.EXPIRED))
        val result = try {
            val request = requireNotNull(config.authRequest(CloudServerConfig.AuthRoute.LOCAL_LOGOUT, old.accessToken))
            if (cancelled(ticket)) Result.Rejected(Failure.CANCELLED)
            else when (val reply = send(request, null)) {
                is CloudAuthTransport.Result.Rejected -> rejected(reply)
                is CloudAuthTransport.Result.Reply -> try {
                    if (reply.status == 204 && reply.json.isEmpty()) Result.RemoteLogoutAccepted
                    else Result.Rejected(Failure.INVALID_RESPONSE)
                } finally { reply.json.fill(0) }
            }
        } catch (_: Exception) { Result.Rejected(Failure.INVALID_RESPONSE) }
        return finish(ticket, null, result)
    }
    private fun authenticate(ticket: Ticket, route: CloudServerConfig.AuthRoute, body: ByteArray,
                             email: String, expectedId: UUID?, organizationId: UUID? = null): Result {
        var next: CloudSessionPreflight.Candidate? = null
        var verifiedAt: Long? = null
        val result = try {
            val start = elapsedMs()
            val request = requireNotNull(config.authRequest(route))
            if (cancelled(ticket)) Result.Rejected(Failure.CANCELLED)
            else when (val reply = send(request, body)) {
                is CloudAuthTransport.Result.Rejected -> rejected(reply)
                is CloudAuthTransport.Result.Reply -> {
                    val candidate = try {
                        if (reply.status == 200) CloudSessionPreflight.parseSession(reply.json, email, start, elapsedMs(), expectedId) else null
                    } finally { reply.json.fill(0) }
                    if (candidate == null) Result.Rejected(Failure.INVALID_RESPONSE)
                    else if (cancelled(ticket)) Result.Rejected(Failure.CANCELLED)
                    else if (!candidate.usableAt(elapsedMs())) Result.Rejected(Failure.EXPIRED)
                    else {
                        val verifyStart = elapsedMs()
                        when (val user = send(requireNotNull(config.authRequest(CloudServerConfig.AuthRoute.CURRENT_USER, candidate.accessToken)), null)) {
                            is CloudAuthTransport.Result.Rejected -> rejected(user)
                            is CloudAuthTransport.Result.Reply -> {
                                val matches = try { user.status == 200 && CloudSessionPreflight.matchesCurrentUser(user.json, candidate) }
                                    finally { user.json.fill(0) }
                                val received = elapsedMs()
                                if (!matches) Result.Rejected(Failure.IDENTITY_MISMATCH)
                                else if (received < verifyStart || !candidate.usableAt(received)) Result.Rejected(Failure.EXPIRED)
                                else if (organizationId == null) {
                                    next = candidate; verifiedAt = received; Result.Confirmed(candidate.userId)
                                } else if (cancelled(ticket)) Result.Rejected(Failure.CANCELLED)
                                else when (val membership = send(requireNotNull(config.membershipRequest(
                                    organizationId, candidate.userId, candidate.accessToken)), null)) {
                                    is CloudAuthTransport.Result.Rejected -> rejected(membership)
                                    is CloudAuthTransport.Result.Reply -> {
                                        val role = try {
                                            if (membership.status == 200)
                                                CloudSessionPreflight.parseMembership(membership.json, organizationId, candidate.userId)
                                            else null
                                        } finally { membership.json.fill(0) }
                                        val membershipAt = elapsedMs()
                                        if (membershipAt < received || !candidate.usableAt(membershipAt))
                                            Result.Rejected(Failure.EXPIRED)
                                        else if (role == null) Result.Rejected(Failure.MEMBERSHIP_REJECTED)
                                        else {
                                            next = candidate; verifiedAt = membershipAt
                                            Result.MembershipObserved(organizationId, candidate.userId, role)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        } catch (_: Exception) { Result.Rejected(Failure.INVALID_RESPONSE) }
        finally { body.fill(0) }
        return finish(ticket, next, result, verifiedAt, organizationId)
    }
    private fun rejected(reply: CloudAuthTransport.Result.Rejected) = Result.Rejected(Failure.TRANSPORT, reply.reason, reply.status)

    private fun jsonBody(vararg fields: Pair<String, String>): ByteArray? {
        fun quote(value: String): String? {
            val out = StringBuilder("\"")
            var i = 0
            while (i < value.length) {
                val c = value[i++]
                when {
                    c == '"' || c == '\\' -> out.append('\\').append(c)
                    c.code < 32 -> out.append("\\u").append(c.code.toString(16).padStart(4, '0'))
                    Character.isHighSurrogate(c) -> {
                        if (i >= value.length || !Character.isLowSurrogate(value[i])) return null
                        out.append(c).append(value[i++])
                    }
                    Character.isLowSurrogate(c) -> return null
                    else -> out.append(c)
                }
            }
            return out.append('"').toString()
        }
        val pairs = mutableListOf<String>()
        for ((name, value) in fields) pairs += "\"$name\":" + (quote(value) ?: return null)
        return pairs.joinToString(",", "{", "}").toByteArray(Charsets.UTF_8).let {
            if (it.size in 1..CloudAuthTransport.MAX_REQUEST_BYTES) it else { it.fill(0); null }
        }
    }
}
