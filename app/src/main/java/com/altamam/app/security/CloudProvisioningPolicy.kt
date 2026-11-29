package com.altamam.app.security

import java.net.URI
import java.util.Locale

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
    internal class AuthRequest internal constructor(
        config: HostedConfig,
        route: AuthRoute,
        private val accessToken: String?
    ) {
        val url = config.endpoint + route.path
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
