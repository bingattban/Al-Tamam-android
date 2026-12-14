package com.altamam.app.security

import java.util.UUID

/** Correlation metadata for the trusted, synthetic recovery composition.
 * Not authentication, authorization, a sendable request or a receipt. */
internal class OrdinaryEditReservation internal constructor(
    val organizationId: UUID, val actorId: UUID, val sessionId: UUID,
    val employeeId: UUID, val day: java.time.LocalDate, val ticketId: UUID,
    val baseRevision: Long, val statusId: UUID
) {
    override fun toString() = "OrdinaryEditReservation(redacted)"
}

/** Point-in-time observation of the exact natural key under the expected
 * account/session. No receipt, mutation authorization or absence inference.
 */
internal class BaselineAttendanceObserved internal constructor(
    val organizationId: UUID, val actorId: UUID, val sessionId: UUID,
    val employeeId: UUID, val day: java.time.LocalDate, val statusId: UUID,
    val revision: Long
) {
    override fun toString() = "BaselineAttendanceObserved(redacted)"
}

/** Fresh exact read-scope observation; invalidated by any new Auth operation.
 * Only a point-in-time server observation, never write authorization.
 */
internal class BaselineScopeObserved internal constructor(
    val organizationId: UUID, val actorId: UUID, val sessionId: UUID,
    val employeeId: UUID, val day: java.time.LocalDate,
    private val live: () -> Boolean
) {
    fun isCurrent(): Boolean = try { live() } catch (_: Exception) { false }
    override fun toString() = "BaselineScopeObserved(redacted)"
}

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
                         val organizationId: UUID?,
                         val role: CloudSessionPreflight.MembershipRole?) { var cancelled = false }
    private var activeOrganizationId: UUID? = null
    private var activeRole: CloudSessionPreflight.MembershipRole? = null
    private var activeVerifiedAt: Long? = null
    private var active: CloudSessionPreflight.Candidate? = null
    private var pending: Ticket? = null
    private var editBinding: EditBinding? = null
    private var lastDailyBoard: Result.DailyBoardObserved? = null
    private var baselineScopeMarker: Any? = null

    @Synchronized private fun begin(preserveEdit: Boolean = false): Ticket? {
        if (pending != null) return null
        baselineScopeMarker = null
        if (!preserveEdit) { editBinding = null; lastDailyBoard = null }
        return Ticket(active, activeVerifiedAt, activeOrganizationId, activeRole).also {
            pending = it; active = null; activeVerifiedAt = null; activeOrganizationId = null; activeRole = null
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
            val role = when (result) {
                is Result.MembershipObserved -> result.role
                is Result.EmployeeScopeObserved -> result.role
                is Result.RosterObserved -> result.role
                is Result.DailyBoardObserved -> result.role
                else -> null
            }
            if (organizationId != null && role == null) return Result.Rejected(Failure.MEMBERSHIP_REJECTED)
            activeVerifiedAt = now
            activeOrganizationId = organizationId
            activeRole = role.takeIf { organizationId != null }
        }
        active = next
        lastDailyBoard = if (next != null) result as? Result.DailyBoardObserved else null
        return result
    }
    @Synchronized private fun cancelled(ticket: Ticket): Boolean = pending !== ticket || ticket.cancelled

    /** Immediately invalidate local state, including any in-flight reply. No remote revocation claim. */
    @Synchronized fun clear() { baselineScopeMarker = null; editBinding = null; lastDailyBoard = null; active = null; activeVerifiedAt = null; activeOrganizationId = null; activeRole = null; pending?.cancelled = true }

    /** Opaque flow; callers never receive the access token or client instance. */
    internal inner class BoundAttendanceEdit internal constructor() {
        fun begin(): AttendanceEditClient.Result = runBoundEdit(this, null)
        fun submit(statusId: UUID): AttendanceEditClient.Result =
            if (statusId == UUID(0, 0)) AttendanceEditClient.Result.NotSent else runBoundEdit(this, statusId)
        fun discard() = discardEdit(this)
        override fun toString() = "BoundAttendanceEdit(redacted)"
    }
    private class EditBinding(
        val flow: BoundAttendanceEdit, val candidate: CloudSessionPreflight.Candidate,
        val organization: UUID, val role: CloudSessionPreflight.MembershipRole,
        val employee: UUID, val day: java.time.LocalDate, val client: AttendanceEditClient
    ) {
        var opened: AttendanceEditClient.Ticket? = null
        var reserveRecovery: ((OrdinaryEditReservation) -> Boolean)? = null
        var reviewDay: (() -> java.time.LocalDate)? = null
        var reviewedStatus: UUID? = null
    }

    /** No default network opener, UI activation or durable outbox. The trusted
     * composition supplies the separately approved origin. */
    @Synchronized fun prepareAttendanceEdit(
        organization: UUID, role: CloudSessionPreflight.MembershipRole, employee: UUID,
        day: java.time.LocalDate, approvedOrigin: String,
        open: ((java.net.URL) -> javax.net.ssl.HttpsURLConnection)? = null
    ): BoundAttendanceEdit? {
        if (open == null || pending != null || editBinding != null ||
            organization == UUID(0, 0) || employee == UUID(0, 0) ||
            activeOrganizationId != organization || activeRole != role || day.year !in 1..9999) return null
        val old = active ?: return null
        val verified = activeVerifiedAt ?: return null
        val now = elapsedMs()
        if (now < verified || !old.usableAt(now)) { clear(); return null }
        val session = editSessionId(old) ?: return null
        return try {
            val flow = BoundAttendanceEdit()
            val client = AttendanceEditClient(approvedOrigin,
                AttendanceEditClient.Session(organization, old.userId, session, old.accessToken),
                { editCurrent(flow) }, open)
            editBinding = EditBinding(flow, old, organization, role, employee, day, client)
            flow
        } catch (_: Exception) { null }
    }

    /** Decode session ID for correlation ONLY, never trust decoded role or
     * signature. Gateway independently validates signed JWT and live session. */
    private fun editSessionId(candidate: CloudSessionPreflight.Candidate): UUID? = try {
        val encoded = candidate.accessToken.split('.')[1]
        val bytes = java.util.Base64.getUrlDecoder().decode(encoded)
        try {
            require(bytes.size in 1..12288 && java.util.Base64.getUrlEncoder().withoutPadding()
                .encodeToString(bytes) == encoded)
            val claims = StrictCloudJson.parse(bytes)
            require(claims["iss"] == config.endpoint + "/auth/v1" &&
                claims["sub"] == candidate.userId.toString() && claims["role"] == "authenticated" &&
                claims["is_anonymous"] == false &&
                (claims["aud"] == "authenticated" || claims["aud"] == listOf("authenticated")))
            val raw = claims["session_id"] as? String ?: error("Invalid session identifier")
            UUID.fromString(raw).also { require(it != UUID(0, 0) && it.toString() == raw) }
        } finally { bytes.fill(0) }
    } catch (_: Exception) { null }

    @Synchronized private fun discardEdit(flow: BoundAttendanceEdit) {
        if (editBinding?.flow === flow) {
            editBinding = null
            pending?.cancelled = true
        }
    }

    @Synchronized private fun editCurrent(flow: BoundAttendanceEdit): Boolean {
        val binding = editBinding ?: return false
        val ticket = pending ?: return false
        val verified = ticket.verifiedAt ?: return false
        val now = elapsedMs()
        return binding.flow === flow && !ticket.cancelled &&
            ticket.previous === binding.candidate && ticket.organizationId == binding.organization && ticket.role == binding.role &&
            now >= verified && binding.candidate.usableAt(now)
    }

    @Synchronized private fun reserveEdit(flow: BoundAttendanceEdit, status: UUID?): Pair<EditBinding, Ticket>? {
        val binding = editBinding ?: return null
        if (binding.flow !== flow || pending != null || active !== binding.candidate ||
            activeOrganizationId != binding.organization || activeRole != binding.role ||
            (status == null) != (binding.opened == null)) return null
        val ticket = begin(preserveEdit = true) ?: return null
        return binding to ticket
    }

    /** Fresh identity, membership and employee visibility before each gateway
     * request. Hold the same single-flight ticket through the response. */
    private fun runBoundEdit(flow: BoundAttendanceEdit, status: UUID?): AttendanceEditClient.Result {
        val (binding, ticket) = reserveEdit(flow, status) ?: return AttendanceEditClient.Result.NotSent
        val old = binding.candidate
        var last = ticket.verifiedAt ?: Long.MAX_VALUE
        var reachedGateway = false
        val result = try {
            fun observe(request: CloudServerConfig.AuthRequest, check: (ByteArray) -> Boolean): Boolean {
                if (!editCurrent(flow)) return false
                val before = elapsedMs()
                if (before < last || !old.usableAt(before)) return false
                val accepted = when (val reply = send(request, null)) {
                    is CloudAuthTransport.Result.Rejected -> false
                    is CloudAuthTransport.Result.Reply -> try {
                        reply.status == 200 && check(reply.json)
                    } finally { reply.json.fill(0) }
                }
                val received = elapsedMs()
                if (!accepted || received < before || !old.usableAt(received) || !editCurrent(flow)) return false
                last = received
                return true
            }
            if (!observe(requireNotNull(config.authRequest(CloudServerConfig.AuthRoute.CURRENT_USER, old.accessToken))) {
                    CloudSessionPreflight.matchesCurrentUser(it, old)
                } || !observe(requireNotNull(config.membershipRequest(binding.organization, old.userId, old.accessToken))) {
                    CloudSessionPreflight.parseMembership(it, binding.organization, old.userId) == binding.role
                } || !observe(requireNotNull(config.employeeIdentityRequest(binding.organization, binding.employee, old.accessToken))) {
                    CloudSessionPreflight.parseEmployeeVisibility(it, binding.organization, binding.employee) == true
                } || !editCurrent(flow)) {
                AttendanceEditClient.Result.NotSent
            } else {
                val recovery = binding.reserveRecovery
                val opened = binding.opened
                // This guard runs only for a reviewed save, after fresh identity/scope
                // checks and before the transport sees the submit request.
                val reserved = if (status == null || recovery == null) true else {
                    val session = editSessionId(old)
                    session != null && opened != null &&
                        binding.reviewedStatus == status &&
                        binding.reviewDay?.invoke() == binding.day &&
                        recovery(OrdinaryEditReservation(binding.organization, old.userId, session,
                            opened.employeeId, opened.day, opened.ticketId, opened.baseRevision, status)) &&
                        binding.reviewDay?.invoke() == binding.day
                }
                if (!reserved || !editCurrent(flow)) AttendanceEditClient.Result.NotSent
                else {
                    reachedGateway = true
                    if (status == null) binding.client.begin(binding.employee, binding.day)
                    else binding.client.submit(requireNotNull(opened), status)
                }
            }
        } catch (_: Exception) {
            if (reachedGateway) AttendanceEditClient.Result.Unconfirmed else AttendanceEditClient.Result.NotSent
        }
        return synchronized(this) {
            val valid = editCurrent(flow) && elapsedMs() >= last
            val accepted = valid && (result is AttendanceEditClient.Result.Opened ||
                result is AttendanceEditClient.Result.Committed || result is AttendanceEditClient.Result.Conflict)
            val authResult = if (accepted) Result.MembershipObserved(binding.organization, old.userId, binding.role)
                else Result.Rejected(Failure.CANCELLED)
            val finished = finish(ticket, old.takeIf { accepted }, authResult, last)
            if (finished is Result.MembershipObserved && result is AttendanceEditClient.Result.Opened && status == null) {
                binding.opened = result.ticket
                result
            } else {
                editBinding = null
                binding.opened = null
                if (finished is Result.MembershipObserved) result
                else if (reachedGateway) AttendanceEditClient.Result.Unconfirmed else AttendanceEditClient.Result.NotSent
            }
        }
    }


    /** Isolated recovery read. Hold the same Auth ticket before, during and after
     * the single gateway request. An approved origin and opener must be supplied
     * explicitly; correlated bytes are not independent channel evidence.
     */
    fun readAttendanceReceipt(organization: UUID, role: CloudSessionPreflight.MembershipRole,
        employee: UUID, request: ByteArray, approvedOrigin: String,
        recoveryCurrent: () -> Boolean,
        requireSigned: Boolean = false,
        open: ((java.net.URL) -> javax.net.ssl.HttpsURLConnection)? = null
    ): AttendanceReceiptClient.Result {
        fun recoveryLive(): Boolean = try { recoveryCurrent() } catch (_: Exception) { false }
        if (open == null || organization == UUID(0,0) || employee == UUID(0,0) ||
            request.size !in 1..4096 || !recoveryLive()) return AttendanceReceiptClient.Result.NotSent
        val body = request.copyOf()
        try {
            val fields = try { StrictCloudJson.parse(body) } catch (_: Exception) {
                return AttendanceReceiptClient.Result.NotSent
            }
            if (fields["organization_id"] != organization.toString() ||
                fields["employee_id"] != employee.toString() ||
                fields["protocol"] != "attendance-receipt-v1" || fields["action"] != "lookup")
                return AttendanceReceiptClient.Result.NotSent
            val reserved = synchronized(this) {
                val old = active ?: return AttendanceReceiptClient.Result.NotSent
                val verified = activeVerifiedAt ?: return AttendanceReceiptClient.Result.NotSent
                if (pending != null || editBinding != null || activeOrganizationId != organization || activeRole != role)
                    return AttendanceReceiptClient.Result.NotSent
                val now = elapsedMs()
                if (now < verified || !old.usableAt(now)) {
                    clear()
                    return AttendanceReceiptClient.Result.NotSent
                }
                val sid = editSessionId(old) ?: return AttendanceReceiptClient.Result.NotSent
                if (fields["actor_user_id"] != old.userId.toString() ||
                    fields["session_id"] != sid.toString()) return AttendanceReceiptClient.Result.NotSent
                val ticket = begin() ?: return AttendanceReceiptClient.Result.NotSent
                Triple(old, sid, ticket)
            }
            val (old, sid, ticket) = reserved
            var last = ticket.verifiedAt ?: Long.MAX_VALUE
            var attempted = false
            var scopeConfirmed = false
            fun authLive(): Boolean = synchronized(this) {
                val now = elapsedMs()
                pending === ticket && !ticket.cancelled && ticket.previous === old &&
                    ticket.organizationId == organization && ticket.role == role && now >= last && old.usableAt(now)
            }
            fun current(): Boolean = authLive() && recoveryLive()
            fun observe(req: CloudServerConfig.AuthRequest, check: (ByteArray) -> Boolean): Boolean {
                if (!current()) return false
                val before = elapsedMs()
                if (before < last || !old.usableAt(before)) return false
                val accepted = when (val reply = send(req, null)) {
                    is CloudAuthTransport.Result.Rejected -> false
                    is CloudAuthTransport.Result.Reply -> try {
                        reply.status == 200 && check(reply.json)
                    } finally { reply.json.fill(0) }
                }
                val received = elapsedMs()
                if (!accepted || received < before || !old.usableAt(received) || !current()) return false
                last = received
                return true
            }
            fun scope(): Boolean =
                observe(requireNotNull(config.authRequest(CloudServerConfig.AuthRoute.CURRENT_USER, old.accessToken))) {
                    CloudSessionPreflight.matchesCurrentUser(it, old)
                } && observe(requireNotNull(config.membershipRequest(organization, old.userId, old.accessToken))) {
                    CloudSessionPreflight.parseMembership(it, organization, old.userId) == role
                } && observe(requireNotNull(config.employeeIdentityRequest(organization, employee, old.accessToken))) {
                    CloudSessionPreflight.parseEmployeeVisibility(it, organization, employee) == true
                }
            val result = try {
                val client = AttendanceReceiptClient(approvedOrigin,
                    AttendanceEditClient.Session(organization, old.userId, sid, old.accessToken),
                    ::current, requireSigned, open)
                if (!scope() || !current()) AttendanceReceiptClient.Result.NotSent
                else {
                    attempted = true
                    val reply = client.lookup(body)
                    // Even a correlated response must survive a fresh Auth/scope read.
                    scopeConfirmed = scope() && current()
                    if (scopeConfirmed) reply else AttendanceReceiptClient.Result.Unconfirmed
                }
            } catch (_: Exception) {
                if (attempted) AttendanceReceiptClient.Result.Unconfirmed else AttendanceReceiptClient.Result.NotSent
            }
            val recoveryStillLive = recoveryLive()
            return synchronized(this) {
                val accepted = scopeConfirmed && recoveryStillLive && authLive()
                val finished = finish(ticket, old.takeIf { accepted },
                    if (accepted) Result.MembershipObserved(organization, old.userId, role)
                    else Result.Rejected(Failure.CANCELLED), last)
                if (finished is Result.MembershipObserved) result
                else if (attempted) AttendanceReceiptClient.Result.Unconfirmed
                else AttendanceReceiptClient.Result.NotSent
            }
        } finally { body.fill(0) }
    }


    fun readAttendanceBaseline(organization: UUID, actor: UUID, sessionId: UUID,
        role: CloudSessionPreflight.MembershipRole, employee: UUID, day: java.time.LocalDate,
        recoveryCurrent: () -> Boolean
    ): BaselineAttendanceObserved? =
        observeBaseline(organization,actor,sessionId,role,employee,day,recoveryCurrent,true)?.second

    fun readAttendanceBaselineScope(organization: UUID, actor: UUID, sessionId: UUID,
        role: CloudSessionPreflight.MembershipRole, employee: UUID, day: java.time.LocalDate,
        recoveryCurrent: () -> Boolean
    ): BaselineScopeObserved? =
        observeBaseline(organization,actor,sessionId,role,employee,day,recoveryCurrent,false)?.first

    private fun observeBaseline(organization: UUID, actor: UUID, sessionId: UUID,
        role: CloudSessionPreflight.MembershipRole, employee: UUID, day: java.time.LocalDate,
        recoveryCurrent: () -> Boolean, includeRow: Boolean
    ): Pair<BaselineScopeObserved,BaselineAttendanceObserved?>? {
        fun recoveryLive(): Boolean = try { recoveryCurrent() } catch (_: Exception) { false }
        if (listOf(organization,actor,sessionId,employee).any { it == UUID(0,0) } ||
            day.year !in 1..9999 || !recoveryLive()) return null
        val reserved = synchronized(this) {
            val old = active ?: return null
            val verified = activeVerifiedAt ?: return null
            if (pending != null || editBinding != null || activeOrganizationId != organization || activeRole != role ||
                old.userId != actor || editSessionId(old) != sessionId) return null
            val now = elapsedMs()
            if (now < verified || !old.usableAt(now)) { clear(); return null }
            val ticket = begin() ?: return null
            old to ticket
        }
        val (old,ticket) = reserved
        var last = ticket.verifiedAt ?: Long.MAX_VALUE
        fun authLive(): Boolean = synchronized(this) {
            val now = elapsedMs()
            pending === ticket && !ticket.cancelled && ticket.previous === old &&
                ticket.organizationId == organization && ticket.role == role && now >= last && old.usableAt(now)
        }
        fun current() = authLive() && recoveryLive()
        fun observe(req: CloudServerConfig.AuthRequest, check: (ByteArray) -> Boolean): Boolean {
            if (!current()) return false
            val before = elapsedMs()
            if (before < last || !old.usableAt(before)) return false
            val accepted = when (val reply = send(req,null)) {
                is CloudAuthTransport.Result.Rejected -> false
                is CloudAuthTransport.Result.Reply -> try {
                    reply.status == 200 && check(reply.json)
                } finally { reply.json.fill(0) }
            }
            val received = elapsedMs()
            if (!accepted || received < before || !old.usableAt(received) || !current()) return false
            last = received
            return true
        }
        fun scope(): Boolean =
            observe(requireNotNull(config.authRequest(CloudServerConfig.AuthRoute.CURRENT_USER,old.accessToken))) {
                CloudSessionPreflight.matchesCurrentUser(it,old)
            } && observe(requireNotNull(config.membershipRequest(organization,actor,old.accessToken))) {
                CloudSessionPreflight.parseMembership(it,organization,actor) == role
            } && observe(requireNotNull(config.employeeIdentityRequest(organization,employee,old.accessToken))) {
                CloudSessionPreflight.parseEmployeeVisibility(it,organization,employee) == true
            }
        var row: CloudSessionPreflight.DailyAttendance? = null
        val valid = try {
            scope() && (!includeRow || (observe(requireNotNull(config.attendanceBaselineRequest(organization,employee,day,old.accessToken))) {
                val exact = CloudSessionPreflight.parseDailyAttendance(it,organization,day)?.singleOrNull()
                row = exact?.takeIf { r -> r.employeeId == employee }
                row != null
            } && scope())) && current()
        } catch (_: Exception) { false }
        val stillLive = recoveryLive()
        return synchronized(this) {
            val accepted = valid && stillLive && authLive()
            val result = finish(ticket,old.takeIf { accepted },
                if (accepted) Result.MembershipObserved(organization,actor,role)
                else Result.Rejected(Failure.SCOPE_REJECTED),last)
            if (result !is Result.MembershipObserved) null
            else {
                val marker = Any()
                baselineScopeMarker = marker
                val proof = BaselineScopeObserved(organization,actor,sessionId,employee,day) {
                    synchronized(this) {
                        val now = elapsedMs()
                        baselineScopeMarker === marker && pending == null &&
                            activeOrganizationId == organization && activeRole == role && now >= last &&
                            active?.let { it.userId == actor && it.usableAt(now) } == true
                    }
                }
                proof to row?.let { BaselineAttendanceObserved(organization,actor,sessionId,employee,day,it.statusId,it.revision) }
            }
        }
    }

    /** Immutable review of a row from the last successful daily observation.
     * Review does not grant write permission or imply a database snapshot. */
    internal class DailyEditReview internal constructor(
        internal val board: Result.DailyBoardObserved,
        val employee: CloudSessionPreflight.RosterEmployee,
        val desired: CloudSessionPreflight.DailyStatus,
        val previous: CloudSessionPreflight.DailyStatus?,
        val revision: Long
    ) {
        val day get() = board.day
        override fun toString() = "DailyEditReview(redacted)"
    }

    @Synchronized fun reviewDailyEdit(board: Result.DailyBoardObserved, employeeId: UUID,
                                     statusId: UUID, officialToday: java.time.LocalDate): DailyEditReview? {
        val old = active ?: return null
        val verified = activeVerifiedAt ?: return null
        val now = elapsedMs()
        if (now < verified || !old.usableAt(now)) { clear(); return null }
        if (pending != null || editBinding != null || lastDailyBoard !== board ||
            board.userId != old.userId || board.organizationId != activeOrganizationId || board.role != activeRole ||
            board.day != officialToday) return null
        val employee = board.employees.singleOrNull { it.id == employeeId } ?: return null
        val desired = board.statuses.singleOrNull { it.id == statusId && !it.archived } ?: return null
        val entry = board.attendance.singleOrNull { it.employeeId == employeeId }
        val previous = if (entry == null) null else
            board.statuses.singleOrNull { it.id == entry.statusId } ?: return null
        if (previous?.id == desired.id) return null
        return DailyEditReview(board, employee, desired, previous, entry?.revision ?: 0L)
    }

    sealed interface ReviewOutcome {
        data object Ready : ReviewOutcome
        data object Stale : ReviewOutcome
        data object NotSent : ReviewOutcome
        data object Unconfirmed : ReviewOutcome
        data class Saved(val revision: Long) : ReviewOutcome
        data class Conflict(val revision: Long, val previousRole: String?, val operationLabel: String) : ReviewOutcome
    }

    /** Worker-thread-only review flow. Never expose the transport ticket or
     * silently replace a stale review. No override or automatic resend. */
    internal class ReviewedAttendanceEdit internal constructor(
        private val review: DailyEditReview, private val flow: BoundAttendanceEdit,
        private val officialToday: () -> java.time.LocalDate
    ) {
        private var phase = 0
        @Synchronized fun open(): ReviewOutcome {
            if (phase != 0) return ReviewOutcome.NotSent
            phase = 2
            if (officialToday() != review.day) { flow.discard(); return ReviewOutcome.Stale }
            return when (val outcome = flow.begin()) {
                is AttendanceEditClient.Result.Opened -> {
                    if (outcome.ticket.baseRevision != review.revision ||
                        outcome.ticket.currentStatusId != review.previous?.id ||
                        outcome.ticket.employeeId != review.employee.id || outcome.ticket.day != review.day ||
                        officialToday() != review.day) {
                        flow.discard()
                        ReviewOutcome.Stale
                    } else {
                        phase = 1
                        ReviewOutcome.Ready
                    }
                }
                AttendanceEditClient.Result.NotSent -> { flow.discard(); ReviewOutcome.NotSent }
                else -> { flow.discard(); ReviewOutcome.Unconfirmed }
            }
        }

        @Synchronized fun save(): ReviewOutcome {
            if (phase != 1) return ReviewOutcome.NotSent
            phase = 2
            if (officialToday() != review.day) { flow.discard(); return ReviewOutcome.Stale }
            return when (val outcome = flow.submit(review.desired.id)) {
                is AttendanceEditClient.Result.Committed -> ReviewOutcome.Saved(outcome.revision)
                is AttendanceEditClient.Result.Conflict -> ReviewOutcome.Conflict(
                    outcome.revision, outcome.previousRole, outcome.operationLabel)
                AttendanceEditClient.Result.NotSent -> { flow.discard(); ReviewOutcome.NotSent }
                else -> { flow.discard(); ReviewOutcome.Unconfirmed }
            }
        }
        fun discard() = flow.discard()
        override fun toString() = "ReviewedAttendanceEdit(redacted)"
    }

    /** Only trusted test composition supplies an opener. The pilot UI uses
     * reviewDailyEdit alone until the gateway and durable recovery are approved. */
    @Synchronized fun prepareReviewedEdit(review: DailyEditReview, approvedOrigin: String,
        officialToday: () -> java.time.LocalDate,
        open: ((java.net.URL) -> javax.net.ssl.HttpsURLConnection)? = null
    ): ReviewedAttendanceEdit? {
        if (open == null) return null
        val checked = reviewDailyEdit(review.board, review.employee.id, review.desired.id, officialToday())
            ?: return null
        if (checked.revision != review.revision || checked.previous?.id != review.previous?.id) return null
        val flow = prepareAttendanceEdit(checked.board.organizationId, checked.board.role,
            checked.employee.id, checked.day, approvedOrigin, open) ?: return null
        return ReviewedAttendanceEdit(checked, flow, officialToday)
    }

    /** Isolated composition with mandatory durable reservation before submit.
     * The callback must persist the exact operation in the current account's
     * recovery store and return true only after successful persistence. It
     * receives no token; it must not transmit or infer settlement.
     * Existing non-recoverable composition remains synthetic-test-only.
     */
    @Synchronized fun prepareRecoverableReviewedEdit(review: DailyEditReview, approvedOrigin: String,
        officialToday: () -> java.time.LocalDate,
        reserve: (OrdinaryEditReservation) -> Boolean,
        open: ((java.net.URL) -> javax.net.ssl.HttpsURLConnection)? = null
    ): ReviewedAttendanceEdit? {
        val prepared = prepareReviewedEdit(review, approvedOrigin, officialToday, open) ?: return null
        val binding = checkNotNull(editBinding)
        binding.reserveRecovery = reserve
        binding.reviewDay = officialToday
        binding.reviewedStatus = review.desired.id
        return prepared
    }

    /** Cached identity for diagnostics only. Never use it to authorize a cloud operation. */
    /** Remaining monotonic lifetime of an idle confirmed session only.
     * No token, identity, network access, renewal or authorization is exposed.
     * During a single-flight operation the caller must keep its UI unavailable. */
    @Synchronized fun confirmedSessionRemainingMs(): Long? {
        if (pending != null) return null
        val candidate = active ?: return null
        val verified = activeVerifiedAt ?: run { clear(); return null }
        val now = elapsedMs()
        if (now < verified || !candidate.usableAt(now)) {
            clear()
            return null
        }
        return candidate.expiresAtElapsedMs - now
    }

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
                            else if (ticket.role != null && role != ticket.role)
                                // Preserve the scope probe's established rejection contract.
                                Result.Rejected(if (fixture != null) Failure.SCOPE_REJECTED else Failure.MEMBERSHIP_REJECTED)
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
                                        else if (role == null || (route == CloudServerConfig.AuthRoute.REFRESH && role != ticket.role))
                                            Result.Rejected(Failure.MEMBERSHIP_REJECTED)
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
