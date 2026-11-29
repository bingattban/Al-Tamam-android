package com.altamam.app.ui.state

import com.altamam.app.data.AuthSessionGateway
import com.altamam.app.model.UserFacingErrors
import com.altamam.app.model.UserAccount
import com.altamam.app.util.AppDiagnostics
import com.altamam.app.util.AppDiagnostics.Event
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

internal data class LoginUiState(
    val busy: Boolean = false,
    val pending: Boolean = false,
    val legacy: Boolean = false,
    val authenticated: Boolean = false,
    val freshLogin: Boolean = false,
    val setupCompleted: Boolean = false,
    val error: String = "",
    val setupError: String = ""
)

/** Process-owned, single-flight auth operations. No Activity, callback or credential is retained in state. */
internal class LoginCoordinator(
    private val auth: AuthSessionGateway,
    private val worker: Executor = Executors.newSingleThreadExecutor(),
    private val isSessionCurrent: (Pair<String, Long>) -> Boolean
) {
    // Session identity stays private; it is never exposed through the UI state.
    private data class Outcome(val state: LoginUiState, val owner: Pair<String, Long>? = null)
    private var authenticatedOwner: Pair<String, Long>? = null
    private fun ownerOf(user: UserAccount) = user.sessionOwnerId to user.authVersion
    private val mutableState = MutableStateFlow(LoginUiState())
    val state: StateFlow<LoginUiState> = mutableState.asStateFlow()

    private fun setupFlags(): LoginUiState {
        val pending = auth.isLocalRootSetupPending()
        return LoginUiState(pending = pending, legacy = !pending && auth.needsLegacyCredentialReview())
    }

    fun refresh(): Boolean = submit { previous, previousOwner ->
        val current = runCatching { auth.requireActiveSession() }.getOrNull()
        if (current != null) {
            val owner = ownerOf(current)
            Outcome(LoginUiState(authenticated = true, freshLogin = previous.freshLogin && previousOwner == owner), owner)
        } else Outcome(setupFlags().let { it.copy(setupCompleted = previous.setupCompleted && !it.pending) })
    }

    fun login(name: String, secret: String): Boolean = submit(requireReady = true) { previous, _ ->
        AppDiagnostics.event(Event.LOGIN_REQUEST)
        runCatching { auth.login(name, secret) }.fold(
            onSuccess = {
                AppDiagnostics.event(Event.LOGIN_SUCCESS)
                Outcome(LoginUiState(authenticated = true, freshLogin = true), ownerOf(it))
            },
            onFailure = {
                AppDiagnostics.failure(Event.LOGIN_FAILED, it)
                Outcome(previous.copy(setupCompleted = false, error = UserFacingErrors.message(it, "تعذر تسجيل الدخول")))
            }
        )
    }

    fun completeSetup(secret: String, repeated: String): Boolean = submit(requireReady = true, requirePending = true) { previous, _ ->
        runCatching { auth.completeLocalRootSetup(secret, repeated) }.fold(
            onSuccess = { Outcome(setupFlags().copy(setupCompleted = true)) },
            onFailure = { Outcome(previous.copy(setupCompleted = false, setupError = UserFacingErrors.message(it, "تعذر إعداد حساب الاختبار"))) }
        )
    }

    /** Consume success exactly once; another Activity must recheck the actual session. */
    @Synchronized fun consumeAuthentication(): Boolean? {
        val current = state.value
        if (current.busy || !current.authenticated) return null
        val owner = authenticatedOwner
        authenticatedOwner = null
        // A queued UI effect may run after logout, timeout, or a replacement login.
        // This check is process-local; the destination still validates against the DB.
        if (owner == null || !runCatching { isSessionCurrent(owner) }.getOrDefault(false)) {
            mutableState.value = LoginUiState(error = "تغيرت الجلسة؛ أعد تسجيل الدخول")
            return null
        }
        mutableState.value = LoginUiState()
        return current.freshLogin
    }

    @Synchronized fun consumeSetupCompleted(): Boolean {
        val current = state.value
        if (current.busy || !current.setupCompleted) return false
        mutableState.value = current.copy(setupCompleted = false)
        return true
    }

    @Synchronized private fun submit(requireReady: Boolean = false, requirePending: Boolean = false,
        operation: (LoginUiState, Pair<String, Long>?) -> Outcome): Boolean {
        val previous = state.value
        if (previous.busy || (requireReady && previous.authenticated) || (requirePending && !previous.pending)) return false
        val previousOwner = authenticatedOwner
        authenticatedOwner = null
        mutableState.value = previous.copy(busy = true, error = "", setupError = "", setupCompleted = false)
        try {
            worker.execute {
                val result = runCatching { operation(previous.copy(error = "", setupError = ""), previousOwner) }
                    .getOrElse {
                        AppDiagnostics.failure(Event.AUTH_CHECK_FAILED, it)
                        Outcome(LoginUiState(error = UserFacingErrors.message(it, "تعذر التحقق من بيانات الحساب")))
                    }
                synchronized(this) {
                    authenticatedOwner = result.owner
                    mutableState.value = result.state.copy(busy = false)
                }
            }
        } catch (failure: RuntimeException) {
            AppDiagnostics.failure(Event.AUTH_QUEUE_FAILED, failure)
            mutableState.value = previous.copy(busy = false, authenticated = false, freshLogin = false, setupCompleted = false,
                error = "تعذر بدء عملية المصادقة؛ أعد المحاولة")
            return false
        }
        return true
    }
}
