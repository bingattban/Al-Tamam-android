import com.altamam.app.security.CloudProvisioningPolicy as P
import com.altamam.app.security.SecurityUtils

fun main() {
    var count = 0
    fun test(label: String, block: () -> Unit) { block(); count++; println("PASS $label") }
    val ref = "abcdefghijklmnopqrst"
    val url = "https://$ref.supabase.co"
    val key = "sb_publishable_0123456789abcdef0123456789"
    test("normalized internal email") { check(P.candidateEmail(" Ahmed ") == "ahmed@bingattban.com") }
    test("local rule unchanged") { check(SecurityUtils.validateUsername("abc+def") == null); check(P.candidateEmail("abc+def") == null) }
    test("allowed separators") { check(P.candidateEmail("Abc.123-def_4") == "abc.123-def_4@bingattban.com") }
    for (name in listOf("ab12", "abc@evil.com", "abc def", "abc..def", ".abc", "abc-", "abc\u200b", "abcع", "a".repeat(65), "abc\nxyz")) {
        test("reject invalid name ${count}") { check(P.candidateEmail(name) == null) }
    }
    test("collision all IDs") {
        val findings = P.inspectAccounts(listOf(P.Account("1","ABC","abc@bingattban.com"), P.Account("2"," abc ","abc@bingattban.com")))
        check(findings.toSet() == setOf(P.Finding("1",P.IdentityIssue.DUPLICATE_EMAIL), P.Finding("2",P.IdentityIssue.DUPLICATE_EMAIL)))
    }
    test("mismatch") { check(P.inspectAccounts(listOf(P.Account("1","abc","other@bingattban.com"))) == listOf(P.Finding("1", P.IdentityIssue.EMAIL_MISMATCH))) }
    test("unsupported") { check(P.inspectAccounts(listOf(P.Account("1","abc+def","abc+def@bingattban.com"))).single().issue == P.IdentityIssue.UNSUPPORTED_USERNAME) }
    test("valid inventory") { check(P.inspectAccounts(listOf(P.Account("1","abc","abc@bingattban.com"), P.Account("2","def","def@bingattban.com"))).isEmpty()) }
    test("trusted HTTPS origin") { check(P.acceptsHostedConfig(ref,url,key)); check(P.acceptsHostedConfig(ref,"$url/",key)) }
    for (bad in listOf("http://$ref.supabase.co", "$url.evil.com", "$url:443", "$url/auth/v1", "$url?x=1", "$url#x", "https://evil.com@$ref.supabase.co", "https://$ref.supabase.co@evil.com", "https://bbbbbbbbbbbbbbbbbbbb.supabase.co", "https://$ref.supabase.co.", "https://$ref.supabase.co/%2e", " $url")) {
        test("reject endpoint ${count}") { check(!P.acceptsHostedConfig(ref,bad,key)) }
    }
    for (bad in listOf("sb_secret_0123456789abcdef0123456789", "eyJ.fake.jwt", "service_role", "sb_publishable_short", "$key\n", "")) {
        test("reject key ${count}") { check(!P.acceptsHostedConfig(ref,url,bad)) }
    }
    test("reject malformed trusted reference") { check(!P.acceptsHostedConfig("abc",url,key)) }
    test("unconfigured source stays offline") {
        check(com.altamam.app.security.CloudServerConfig.DATA_SOURCE_MODE == "LOCAL_SQLITE")
        check(com.altamam.app.security.CloudServerConfig.validatedHostedConfig() == null)
    }
    test("source config validates and derives host") {
        val config = com.altamam.app.security.CloudServerConfig.validate(ref,key)!!
        check(config.endpoint == url && config.publishableKey == key)
        check(!config.toString().contains(key) && !config.toString().contains(url))
    }
    test("source config rejects invalid or privileged keys") {
        for (bad in listOf("", "sb_secret_0123456789abcdef0123456789", "eyJ.fake.jwt"))
            check(com.altamam.app.security.CloudServerConfig.validate(ref,bad) == null)
        check(com.altamam.app.security.CloudServerConfig.validate("evil.com",key) == null)
    }
    val hosted = com.altamam.app.security.CloudServerConfig.validate(ref, key)!!
    val routes = com.altamam.app.security.CloudServerConfig.AuthRoute.entries
    val token = "eyJhbGciOiJSUzI1NiJ9.eyJzdWIiOiJ1c2VyIn0.c2ln"
    val expected = listOf(
        "POST" to "/auth/v1/token?grant_type=password",
        "POST" to "/auth/v1/token?grant_type=refresh_token",
        "GET" to "/auth/v1/user",
        "POST" to "/auth/v1/logout?scope=local"
    )
    test("fixed route allowlist") { check(routes.map { it.method to it.path } == expected) }
    for ((i, route) in routes.withIndex()) {
        test("request route $i") {
            val request = hosted.authRequest(route, if (route.requiresSession) token else null)!!
            check(request.url == url + expected[i].second)
            check(request.method == expected[i].first && !request.followRedirects)
            val headers = request.headers()
            check(headers["apikey"] == key)
            check(headers["Accept"] == "application/json")
            check(headers["Content-Type"] == if (request.method == "POST") "application/json" else null)
            check(headers["Authorization"] == if (route.requiresSession) "Bearer $token" else null)
            check(!request.toString().contains(token) && !request.toString().contains(key) && !request.toString().contains(url))
        }
        test("request rejects incorrect session presence $i") {
            check(hosted.authRequest(route, if (route.requiresSession) null else token) == null)
        }
    }
    for (bad in listOf("", "abc", "a.b", "a.b.c.d", "a.b.", "a..c", "a.b.c\r\nX: value", "a.b.c ", key, "a.b." + "x".repeat(16384))) {
        test("reject malformed token $count") {
            for (route in routes.filter { it.requiresSession }) check(hosted.authRequest(route, bad) == null)
        }
    }
    test("cannot construct config with untrusted project") {
        check(runCatching { com.altamam.app.security.CloudServerConfig.HostedConfig("evil.com", key) }.isFailure)
    }
    test("cannot construct config with privileged key") {
        check(runCatching { com.altamam.app.security.CloudServerConfig.HostedConfig(ref, "sb_secret_0123456789abcdef0123456789") }.isFailure)
    }
    test("direct request construction cannot bypass session requirement") {
        for (route in routes) {
            check(runCatching {
                com.altamam.app.security.CloudServerConfig.AuthRequest(hosted, route, if (route.requiresSession) null else token)
            }.isFailure)
        }
    }
    println("$count cloud preflight tests passed")
}
