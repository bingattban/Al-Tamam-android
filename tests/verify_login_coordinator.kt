import com.altamam.app.data.AuthSessionGateway
import com.altamam.app.model.*
import com.altamam.app.ui.state.LoginCoordinator
import com.altamam.app.util.AppDiagnostics
import com.altamam.app.util.AppDiagnostics.Event
import java.util.ArrayDeque
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException
private class ManualExecutor : Executor {
    val tasks = ArrayDeque<Runnable>()
    var reject = false
    override fun execute(command: Runnable) { if (reject) throw RejectedExecutionException(); tasks.add(command) }
    fun runNext() = tasks.removeFirst().run()
}
private class FakeAuth : AuthSessionGateway {
    var user = UserAccount("root", "superadmin", "root@test", "Root", UserRole.SUPER_ADMIN, null, true, true, "", "")
    var active = false
    var pending = true
    var legacy = false
    var loginCalls = 0
    var setupCalls = 0
    var failFlags = false
    override fun requireActiveSession(): UserAccount = if (active) user else throw DomainException("انتهت الجلسة")
    override fun login(usernameInput: String, passwordInput: String): UserAccount {
        loginCalls++
        if (pending || passwordInput != "test-secret") throw DomainException("بيانات غير صحيحة")
        active = true
        user = user.copy(sessionId = "test-session-$loginCalls")
        return user
    }
    override fun isLocalRootSetupPending(): Boolean { if (failFlags) error("private path"); return pending }
    override fun needsLegacyCredentialReview() = legacy
    override fun completeLocalRootSetup(newPassword: String, confirmPassword: String) {
        setupCalls++
        if (!pending || newPassword != confirmPassword) throw DomainException("غير متطابقة")
        pending = false
    }
    override fun saveAuthorizedSettings(settings: AppSettings) = Unit
    override fun logout() { active = false }
    override fun changeOwnPassword(oldPassword: String, newPassword: String, confirmPassword: String) = Unit
}
fun main() {
    val auth = FakeAuth(); val worker = ManualExecutor(); val model = LoginCoordinator(auth, worker) { owner -> auth.active && owner == (auth.user.sessionOwnerId to auth.user.authVersion) }
    var count = 0
    fun pass(label: String) { count++; println("PASS: $label") }
    val diagnosticLines = mutableListOf<Pair<Boolean, String>>()
    AppDiagnostics.configure(true) { failed, message -> diagnosticLines.add(failed to message) }
    check(model.refresh()); check(model.state.value.busy && worker.tasks.size == 1)
    check(!model.refresh() && !model.login("a", "b") && !model.completeSetup("a", "a")); worker.runNext()
    check(model.state.value.pending && !model.state.value.busy); pass("async initial check; competing requests blocked")
    check(model.completeSetup("first", "second")); worker.runNext(); check(model.state.value.setupError == "غير متطابقة" && model.state.value.pending); pass("setup error preserved")
    check(model.completeSetup("test-secret", "test-secret")); check(!model.completeSetup("test-secret", "test-secret")); worker.runNext()
    check(model.refresh()); worker.runNext()
    check(auth.setupCalls == 2 && !model.state.value.pending && model.consumeSetupCompleted() && !model.consumeSetupCompleted()); pass("setup commits once; event consumed once")
    check(!model.completeSetup("test-secret", "test-secret")); pass("setup forbidden when not pending")
    check(model.login("superadmin", "wrong")); worker.runNext(); check(model.state.value.error == "بيانات غير صحيحة" && !model.state.value.authenticated); pass("failed login does not authenticate")
    check(model.login("superadmin", "test-secret")); check(!model.refresh() && !model.login("other", "wrong")); check(!model.state.value.toString().contains("test-secret")); worker.runNext()
    check(model.state.value.authenticated && auth.loginCalls == 2); pass("single flight survives reattachment; no secret in state")
    check(model.refresh()); worker.runNext(); check(model.consumeAuthentication() == true && model.consumeAuthentication() == null); pass("fresh login survives recreation; success consumed once")
    check(model.refresh()); worker.runNext(); check(model.consumeAuthentication() == false); pass("existing active session does not count as fresh login")
    auth.logout(); auth.legacy = true; check(model.refresh()); worker.runNext(); check(!model.state.value.authenticated && model.state.value.legacy); pass("new launch rechecks session after logout")
    check(model.login("superadmin", "test-secret")); worker.runNext()
    worker.reject = true; check(!model.refresh()); check(!model.state.value.authenticated && model.consumeAuthentication() == null)
    worker.reject = false; check(model.refresh()); worker.runNext(); check(model.consumeAuthentication() == false)
    pass("failed revalidation submission cannot consume previous authentication")
    check(model.login("superadmin", "test-secret")); worker.runNext(); auth.logout()
    check(model.consumeAuthentication() == null && !model.state.value.authenticated)
    pass("logout between worker success and UI consumption rejects stale navigation")
    check(model.login("superadmin", "test-secret")); worker.runNext()
    auth.user = auth.user.copy(sessionId = "replacement")
    check(model.consumeAuthentication() == null && !model.state.value.authenticated)
    pass("replacement session cannot consume another session's authentication")
    check(model.login("superadmin", "test-secret")); worker.runNext()
    auth.user = auth.user.copy(sessionId = "replacement-after-refresh")
    check(model.refresh()); worker.runNext(); check(model.consumeAuthentication() == false)
    pass("refresh of a replacement session does not inherit fresh-login flag")
    auth.logout()
    auth.failFlags = true; check(model.refresh()); worker.runNext(); check(!model.state.value.busy && !model.state.value.error.contains("private path") && model.state.value.error.isNotEmpty()); pass("unexpected error sanitized")
    worker.reject = true; check(!model.refresh()); check(!model.state.value.busy); pass("executor failure releases gate")
    worker.reject = false; auth.failFlags = false; check(model.refresh()); worker.runNext(); check(model.state.value.legacy && model.state.value.error.isEmpty()); pass("retry after executor failure")
    check(diagnosticLines.any { !it.first && it.second == "LOGIN_REQUEST" })
    check(diagnosticLines.any { !it.first && it.second == "LOGIN_SUCCESS" })
    check(diagnosticLines.any { it.first && it.second.startsWith("LOGIN_FAILED type=") })
    check(diagnosticLines.any { it.first && it.second.startsWith("AUTH_QUEUE_FAILED type=") })
    check(diagnosticLines.any { it.first && it.second.startsWith("AUTH_CHECK_FAILED type=") })
    check(diagnosticLines.none { it.second.contains("test-secret") || it.second.contains("superadmin") || it.second.contains("private path") })
    pass("auth events observable without credential or exception message disclosure")
    AppDiagnostics.failure(Event.APP_START_FAILED, IllegalStateException("private-token", RuntimeException("nested-secret")))
    check(diagnosticLines.last() == (true to "APP_START_FAILED type=java.lang.IllegalStateException"))
    pass("diagnostics exclude exception messages and nested causes")
    for (operation in AppDiagnostics.Operation.values()) {
        diagnosticLines.clear()
        val payload = Any()
        check(AppDiagnostics.track(operation) { payload } === payload)
        check(diagnosticLines == listOf(false to "${operation.name}_START", false to "${operation.name}_COMPLETE"))
        diagnosticLines.clear()
        val original = IllegalArgumentException("private-path/name.xlsx", RuntimeException("private-record"))
        check(runCatching { AppDiagnostics.track(operation) { throw original } }.exceptionOrNull() === original)
        check(diagnosticLines == listOf(false to "${operation.name}_START", true to "${operation.name}_FAILED type=java.lang.IllegalArgumentException"))
    }
    pass("all seven worker operations preserve results and exceptions without exposing payloads")
    val size = diagnosticLines.size
    AppDiagnostics.configure(false) { failed, message -> diagnosticLines.add(failed to message) }
    AppDiagnostics.event(Event.APP_START)
    AppDiagnostics.failure(Event.APP_START_FAILED, RuntimeException("secret"))
    check(AppDiagnostics.track(AppDiagnostics.Operation.PDF_EXPORT) { 42 } == 42)
    check(diagnosticLines.size == size); pass("production diagnostics disabled")
    AppDiagnostics.configure(true) { _, _ -> error("unavailable logging sink") }
    AppDiagnostics.event(Event.LOGIN_REQUEST)
    AppDiagnostics.failure(Event.LOGIN_FAILED, RuntimeException("secret"))
    check(AppDiagnostics.track(AppDiagnostics.Operation.IMPORT_COMMIT) { 42 } == 42)
    val originalFailure = IllegalStateException("private")
    check(runCatching { AppDiagnostics.track(AppDiagnostics.Operation.IMPORT_COMMIT) { throw originalFailure } }.exceptionOrNull() === originalFailure)
    check(model.login("superadmin", "test-secret")); worker.runNext(); check(model.state.value.authenticated)
    pass("logging failure cannot prevent successful authentication")
    AppDiagnostics.configure(false) { _, _ -> }
    println("$count scenarios passed")
}
