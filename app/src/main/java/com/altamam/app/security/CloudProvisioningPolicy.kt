package com.altamam.app.security

import java.net.URI
import java.util.Locale
import java.util.UUID
import com.altamam.app.model.UserAccount
import com.altamam.app.model.UserRole

/** Offline preflight only. Not authentication, JWT verification or server authorization. */
object CloudProvisioningPolicy {
    enum class IdentityIssue { UNSUPPORTED_USERNAME, EMAIL_MISMATCH, DUPLICATE_EMAIL }
    data class Account(val id: String, val username: String, val internalEmail: String)
    data class Finding(val accountId: String, val issue: IdentityIssue)

    // Conservative subset for new cloud provisioning. Do not change local account rules.
    fun candidateEmail(username: String): String? {
        val name = username.trim()
        if (name.length !in 3..64 || name.count { it in 'a'..'z' || it in 'A'..'Z' } < 3) return null
        if (!name.matches(Regex("[A-Za-z0-9]+(?:[._-][A-Za-z0-9]+)*"))) return null
        return name.lowercase(Locale.ROOT) + SecurityUtils.SUPABASE_DOMAIN
    }

    /** Report all affected accounts; never silently rename, merge or discard an account. */
    fun inspectAccounts(accounts: List<Account>): List<Finding> {
        val findings = mutableListOf<Finding>()
        val byEmail = mutableMapOf<String, MutableList<String>>()
        for (account in accounts) {
            val email = candidateEmail(account.username)
            if (email == null) findings += Finding(account.id, IdentityIssue.UNSUPPORTED_USERNAME)
            else {
                if (account.internalEmail != email) findings += Finding(account.id, IdentityIssue.EMAIL_MISMATCH)
                byEmail.getOrPut(email) { mutableListOf() }.add(account.id)
            }
        }
        for (ids in byEmail.values) if (ids.size > 1) {
            ids.forEach { findings += Finding(it, IdentityIssue.DUPLICATE_EMAIL) }
        }
        return findings
    }

    // Review one organization at a time, using LOCAL employee identifiers.
    // The cloud UUID mapping must be checked separately before migration.
    data class MembershipPlan(
        val localAccountId: String, val authUserId: UUID, val role: UserRole,
        val active: Boolean, val linkedEmployeeId: String?, val scopeEmployeeIds: List<String>?
    )
    enum class MembershipIssue {
        ROOT_COUNT, INVALID_LOCAL_ACCOUNT, DUPLICATE_LOCAL_ACCOUNT, MISSING_PLAN,
        UNKNOWN_ACCOUNT, DUPLICATE_PLAN, INVALID_AUTH_ID, DUPLICATE_AUTH_ID,
        ROLE_MISMATCH, ACTIVE_MISMATCH, LINK_MISMATCH, INVALID_EMPLOYEE_LINK,
        SCOPE_NOT_REVIEWED, UNEXPECTED_SCOPE, DUPLICATE_SCOPE_MEMBER, UNKNOWN_SCOPE_MEMBER
    }
    data class MembershipFinding(val accountId: String?, val issue: MembershipIssue)

    /** Offline migration review, not authorization or a grant generator. No implicit scope.
     * Null scope means not reviewed; an explicitly empty supervisor scope means no access.
     * Historical employees may belong to scope; an active supervisor must link to an active employee.
     */
    fun inspectMemberships(accounts: List<UserAccount>, employeeActive: Map<String, Boolean>,
                           plans: List<MembershipPlan>): List<MembershipFinding> {
        val findings = linkedSetOf<MembershipFinding>()
        fun flag(id: String?, issue: MembershipIssue) { findings += MembershipFinding(id, issue) }
        val byAccount = accounts.groupBy { it.id }
        val byPlan = plans.groupBy { it.localAccountId }
        if (accounts.count { it.role == UserRole.SUPER_ADMIN } != 1)
            flag(null, MembershipIssue.ROOT_COUNT)
        for ((id, rows) in byAccount) {
            if (rows.size != 1) flag(id, MembershipIssue.DUPLICATE_LOCAL_ACCOUNT)
            if (id.isBlank() || rows.any { !it.hasValidRoleShape() ||
                    (it.role == UserRole.SUPER_ADMIN && !it.isActive) })
                flag(id, MembershipIssue.INVALID_LOCAL_ACCOUNT)
            if (id !in byPlan) flag(id, MembershipIssue.MISSING_PLAN)
        }
        for ((id, rows) in byPlan) {
            if (id !in byAccount) flag(id, MembershipIssue.UNKNOWN_ACCOUNT)
            if (rows.size != 1) flag(id, MembershipIssue.DUPLICATE_PLAN)
        }
        for ((authId, rows) in plans.groupBy { it.authUserId }) {
            if (authId == UUID(0, 0)) rows.forEach { flag(it.localAccountId, MembershipIssue.INVALID_AUTH_ID) }
            if (rows.size > 1) rows.forEach { flag(it.localAccountId, MembershipIssue.DUPLICATE_AUTH_ID) }
        }
        for (plan in plans) {
            val id = plan.localAccountId
            val account = byAccount[id]?.singleOrNull()
            if (account != null) {
                if (plan.role != account.role) flag(id, MembershipIssue.ROLE_MISMATCH)
                if (plan.active != account.isActive) flag(id, MembershipIssue.ACTIVE_MISMATCH)
                if (plan.linkedEmployeeId != account.linkedEmployeeId) flag(id, MembershipIssue.LINK_MISMATCH)
            }
            val link = plan.linkedEmployeeId
            if ((link != null && (link.isBlank() || link !in employeeActive)) ||
                (plan.role == UserRole.SUPERVISOR && plan.active && (link == null || employeeActive[link] != true)) ||
                (plan.role == UserRole.SUPER_ADMIN && link != null))
                flag(id, MembershipIssue.INVALID_EMPLOYEE_LINK)
            val scope = plan.scopeEmployeeIds
            if (plan.role == UserRole.SUPERVISOR && plan.active && scope == null)
                flag(id, MembershipIssue.SCOPE_NOT_REVIEWED)
            if ((plan.role != UserRole.SUPERVISOR || !plan.active) && !scope.isNullOrEmpty())
                flag(id, MembershipIssue.UNEXPECTED_SCOPE)
            if (scope != null) {
                if (scope.distinct().size != scope.size) flag(id, MembershipIssue.DUPLICATE_SCOPE_MEMBER)
                if (scope.any { it.isBlank() || it !in employeeActive }) flag(id, MembershipIssue.UNKNOWN_SCOPE_MEMBER)
            }
        }
        return findings.toList()
    }

    /** Accept only the separately trusted project reference, hosted HTTPS origin and modern public key format.
     * This is a syntactic gate, not proof of key validity or project ownership. No custom domains yet.
     */
    fun acceptsHostedConfig(trustedProjectRef: String, endpoint: String, publishableKey: String): Boolean {
        if (!trustedProjectRef.matches(Regex("[a-z0-9]{20}"))) return false
        if (!publishableKey.matches(Regex("sb_publishable_[A-Za-z0-9_-]{16,256}"))) return false
        val uri = try { URI(endpoint) } catch (_: Exception) { return false }
        val expectedHost = "$trustedProjectRef.supabase.co"
        return uri.scheme == "https" && uri.rawAuthority == expectedHost && uri.host == expectedHost &&
            (uri.rawPath == "" || uri.rawPath == "/") && uri.rawQuery == null && uri.rawFragment == null
    }
}

/** Source-owned server provisioning; deliberately disconnected until cloud acceptance. */
object CloudServerConfig {
    const val DATA_SOURCE_MODE = "LOCAL_SQLITE"
    private const val PROJECT_REF = ""
    private const val PUBLISHABLE_KEY = ""

    // Fixed allowlist: no administrative, signup or arbitrary URL operations.
    internal enum class AuthRoute(val method: String, val path: String, val requiresSession: Boolean) {
        PASSWORD("POST", "/auth/v1/token?grant_type=password", false),
        REFRESH("POST", "/auth/v1/token?grant_type=refresh_token", false),
        CURRENT_USER("GET", "/auth/v1/user", true),
        LOCAL_LOGOUT("POST", "/auth/v1/logout?scope=local", true)
    }

    /** A request description only; no I/O, body, retries or session authorization.
     * The future transport must honor followRedirects and independently validate server responses.
     */
    internal class MembershipFilter(val organizationId: UUID, val userId: UUID) {
        init { require(organizationId != UUID(0, 0) && userId != UUID(0, 0)) }
        fun path(): String = "/rest/v1/at_memberships?select=organization_id,user_id,role,active" +
            "&organization_id=eq.$organizationId&user_id=eq.$userId&limit=2"
        override fun toString() = "MembershipFilter(redacted)"
    }

    internal class EmployeeIdentityFilter(val organizationId: UUID, val employeeId: UUID) {
        init { require(organizationId != UUID(0, 0) && employeeId != UUID(0, 0)) }
        fun path(): String = "/rest/v1/at_employees?select=organization_id,id" +
            "&organization_id=eq.$organizationId&id=eq.$employeeId&limit=2"
        override fun toString() = "EmployeeIdentityFilter(redacted)"
    }

    /** Fixed bounded roster read; no caller-supplied URL or filters. */
    internal class ActiveRosterFilter(val organizationId: UUID) {
        init { require(organizationId != UUID(0, 0)) }
        fun path(): String = "/rest/v1/at_employees?select=organization_id,id,employee_code,full_name,rank,shift_id,active" +
            "&organization_id=eq.$organizationId&active=eq.true&order=id.asc&limit=201"
        override fun toString() = "ActiveRosterFilter(redacted)"
    }

    /** Fixed projections for the selected day and its status catalog, including archived references. */
    internal class DailyFilter(val organizationId: UUID, val day: java.time.LocalDate?,
        val employeeId: UUID? = null) {
        init {
            require(organizationId != UUID(0, 0))
            require(day == null || day.year in 1..9999)
            require(employeeId == null || (day != null && employeeId != UUID(0,0)))
        }
        fun path(): String = if (day == null)
            "/rest/v1/at_statuses?select=organization_id,id,name,symbol,color_hex,archived" +
                "&organization_id=eq.$organizationId&order=id.asc&limit=201"
        else if (employeeId != null)
            "/rest/v1/at_attendance?select=organization_id,employee_id,official_date,status_id,revision" +
                "&organization_id=eq.$organizationId&official_date=eq.$day&employee_id=eq.$employeeId&limit=2"
        else
            "/rest/v1/at_attendance?select=organization_id,employee_id,official_date,status_id,revision" +
                "&organization_id=eq.$organizationId&official_date=eq.$day&order=employee_id.asc&limit=201"
        override fun toString() = "DailyFilter(redacted)"
    }

    internal class AuthRequest internal constructor(
        config: HostedConfig,
        route: AuthRoute,
        private val accessToken: String?,
        membership: MembershipFilter? = null,
        employee: EmployeeIdentityFilter? = null,
        roster: ActiveRosterFilter? = null,
        daily: DailyFilter? = null
    ) {
        init { require(membership == null || route == AuthRoute.CURRENT_USER) }
        init { require(employee == null || (membership == null && route == AuthRoute.CURRENT_USER)) }
        init { require(roster == null || (membership == null && employee == null && route == AuthRoute.CURRENT_USER)) }
        init { require(daily == null || (membership == null && employee == null && roster == null && route == AuthRoute.CURRENT_USER)) }
        val url = config.endpoint + (membership?.path() ?: employee?.path() ?: roster?.path() ?: daily?.path() ?: route.path)
        val method = route.method
        internal val needsBody = route == AuthRoute.PASSWORD || route == AuthRoute.REFRESH
        internal val expectsEmptyResponse = route == AuthRoute.LOCAL_LOGOUT
        private val publicKey = config.publishableKey
        init { require(validSession(route, accessToken)) { "Invalid session token for route" } }
        val followRedirects: Boolean = false
        fun headers(): Map<String, String> = buildMap {
            put("apikey", publicKey)
            put("Accept", "application/json")
            if (method == "POST") put("Content-Type", "application/json")
            if (accessToken != null) put("Authorization", "Bearer $accessToken")
        }
        override fun toString(): String = "AuthRequest(redacted)"
    }

    internal class HostedConfig(projectRef: String, val publishableKey: String) {
        val endpoint = "https://$projectRef.supabase.co"
        init { require(CloudProvisioningPolicy.acceptsHostedConfig(projectRef, endpoint, publishableKey)) { "Invalid hosted configuration" } }

        // Structural check only. Do not trust JWT claims until the server verifies the token.
        fun authRequest(route: AuthRoute, accessToken: String? = null): AuthRequest? {
            if (!validSession(route, accessToken)) return null
            return AuthRequest(this, route, accessToken)
        }
        /** Fixed read-only membership query; UUIDs are typed, never caller-supplied URL text. */
        fun membershipRequest(organizationId: UUID, userId: UUID, accessToken: String): AuthRequest? {
            if (!validSession(AuthRoute.CURRENT_USER, accessToken) ||
                organizationId == UUID(0, 0) || userId == UUID(0, 0)) return null
            return AuthRequest(this, AuthRoute.CURRENT_USER, accessToken, MembershipFilter(organizationId, userId))
        }
        /** Typed read-only identity projection; no arbitrary query or write route. */
        fun employeeIdentityRequest(organizationId: UUID, employeeId: UUID, accessToken: String): AuthRequest? {
            if (!validSession(AuthRoute.CURRENT_USER, accessToken) ||
                organizationId == UUID(0, 0) || employeeId == UUID(0, 0)) return null
            return AuthRequest(this, AuthRoute.CURRENT_USER, accessToken,
                employee = EmployeeIdentityFilter(organizationId, employeeId))
        }
        fun activeRosterRequest(organizationId: UUID, accessToken: String): AuthRequest? {
            if (!validSession(AuthRoute.CURRENT_USER, accessToken) || organizationId == UUID(0, 0)) return null
            return AuthRequest(this, AuthRoute.CURRENT_USER, accessToken, roster = ActiveRosterFilter(organizationId))
        }
        fun dailyRequest(organizationId: UUID, day: java.time.LocalDate?, accessToken: String): AuthRequest? {
            if (!validSession(AuthRoute.CURRENT_USER, accessToken) || organizationId == UUID(0, 0) ||
                (day != null && day.year !in 1..9999)) return null
            return AuthRequest(this, AuthRoute.CURRENT_USER, accessToken, daily = DailyFilter(organizationId, day))
        }
        /** Exact natural-key read. A missing row is not proof of deletion or commit. */
        fun attendanceBaselineRequest(organizationId: UUID, employeeId: UUID,
            day: java.time.LocalDate, accessToken: String): AuthRequest? {
            if (!validSession(AuthRoute.CURRENT_USER, accessToken) || organizationId == UUID(0,0) ||
                employeeId == UUID(0,0) || day.year !in 1..9999) return null
            return AuthRequest(this, AuthRoute.CURRENT_USER, accessToken,
                daily = DailyFilter(organizationId, day, employeeId))
        }
        override fun toString(): String = "HostedConfig(redacted)"
    }

    private val ACCESS_TOKEN_FORMAT = Regex("[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+")

    private fun validSession(route: AuthRoute, token: String?): Boolean =
        if (route.requiresSession) token != null && token.length in 5..16384 && ACCESS_TOKEN_FORMAT.matches(token)
        else token == null

    internal fun validatedHostedConfig(): HostedConfig? = validate(PROJECT_REF, PUBLISHABLE_KEY)

    internal fun validate(projectRef: String, publishableKey: String): HostedConfig? {
        val endpoint = "https://$projectRef.supabase.co"
        if (!CloudProvisioningPolicy.acceptsHostedConfig(projectRef, endpoint, publishableKey)) return null
        return HostedConfig(projectRef, publishableKey)
    }
}
