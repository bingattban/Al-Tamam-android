package com.altamam.app.ui.state

import androidx.lifecycle.ViewModel
import com.altamam.app.model.UserAccount
import com.altamam.app.model.UserRole
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

internal enum class BackupAction { CREATE, VERIFY, RESTORE, DAILY_CONFIGURE, DAILY_STATUS, DAILY_EXPORT, SAFETY_EXPORT }
internal fun BackupAction.minimumPassLength(): Int = if (this == BackupAction.CREATE || this == BackupAction.DAILY_CONFIGURE) 12 else 1
internal enum class BackupPhase { IDLE, PASSPHRASE, PICKER, RUNNING, CONFIRM_RESTORE, RESTORING }
internal class BackupRequest(val action: BackupAction, val owner: Pair<String, Long>, val index: Int = 0)
internal class BackupWork(val request: BackupRequest, val pass: String)
internal class RestoreWork(val request: BackupRequest, val bytes: ByteArray, val backupPass: String, val safetyPass: String)
internal data class BackupUiState(
    val canExportFullBackup: Boolean = false,
    val phase: BackupPhase = BackupPhase.IDLE,
    val request: BackupRequest? = null,
    val summary: String = "",
    val needsSeparatePass: Boolean = false
) {
    val busy: Boolean get() = phase != BackupPhase.IDLE
    val operationBusy: Boolean get() = phase == BackupPhase.PICKER || phase == BackupPhase.RUNNING
    val restoring: Boolean get() = phase == BackupPhase.RESTORING
}

/** Main-thread coordinator; secrets never enter StateFlow or saved instance state. */
internal class BackupViewModel : ViewModel() {
    private val mutableState = MutableStateFlow(BackupUiState())
    val state: StateFlow<BackupUiState> = mutableState.asStateFlow()
    private var owner: Pair<String, Long>? = null
    private var pendingPassphrase = ""
    private var restoreBytes: ByteArray? = null
    private var restorePassphrase = ""

    fun openView(user: UserAccount) {
        clearView()
        if (!user.isActive || user.role !in setOf(UserRole.SUPER_ADMIN, UserRole.ADMIN)) return
        owner = user.sessionOwnerId to user.authVersion
        mutableState.value = BackupUiState(canExportFullBackup = user.role == UserRole.SUPER_ADMIN)
    }

    fun begin(action: BackupAction, currentOwner: Pair<String, Long>?, index: Int = 0): BackupRequest? {
        val bound = owner ?: return null
        val s = state.value
        if (bound != currentOwner || s.busy) return null
        if (action !in setOf(BackupAction.VERIFY, BackupAction.RESTORE) && !s.canExportFullBackup) return null
        if (action == BackupAction.DAILY_EXPORT && index !in 0..6 || action == BackupAction.SAFETY_EXPORT && index !in 0..2) return null
        val phase = when (action) {
            BackupAction.DAILY_EXPORT, BackupAction.SAFETY_EXPORT -> BackupPhase.PICKER
            BackupAction.DAILY_STATUS -> BackupPhase.RUNNING
            else -> BackupPhase.PASSPHRASE
        }
        return BackupRequest(action, bound, index).also { mutableState.value = s.copy(phase = phase, request = it) }
    }

    private fun matches(request: BackupRequest, phase: BackupPhase, currentOwner: Pair<String, Long>?): Boolean =
        owner == request.owner && owner == currentOwner && state.value.request === request && state.value.phase == phase

    fun acceptPass(request: BackupRequest, pass: String, currentOwner: Pair<String, Long>?): Boolean {
        if (!matches(request, BackupPhase.PASSPHRASE, currentOwner)) return false
        val minimum = request.action.minimumPassLength()
        if (pass.length < minimum) return false
        pendingPassphrase = pass
        mutableState.value = state.value.copy(phase = if (request.action == BackupAction.DAILY_CONFIGURE) BackupPhase.RUNNING else BackupPhase.PICKER)
        return true
    }

    fun takeWork(request: BackupRequest, currentOwner: Pair<String, Long>?): BackupWork? {
        if (!matches(request, BackupPhase.PICKER, currentOwner) && !matches(request, BackupPhase.RUNNING, currentOwner)) return null
        // Direct work can only consume its passphrase once.
        if (state.value.phase == BackupPhase.RUNNING && (request.action != BackupAction.DAILY_CONFIGURE || pendingPassphrase.isEmpty())) return null
        val pass = pendingPassphrase
        pendingPassphrase = ""
        mutableState.value = state.value.copy(phase = BackupPhase.RUNNING)
        return BackupWork(request, pass)
    }

    fun previewRestore(work: BackupWork, bytes: ByteArray, summary: String, currentOwner: Pair<String, Long>?): Boolean {
        if (work.request.action != BackupAction.RESTORE || !matches(work.request, BackupPhase.RUNNING, currentOwner)) return false
        restoreBytes = bytes
        restorePassphrase = work.pass
        mutableState.value = state.value.copy(phase = BackupPhase.CONFIRM_RESTORE, summary = summary, needsSeparatePass = work.pass.length < 6)
        return true
    }

    fun beginRestore(request: BackupRequest, currentOwner: Pair<String, Long>?, phrase: String, passwordProvided: Boolean, safetyPass: String): RestoreWork? {
        if (!matches(request, BackupPhase.CONFIRM_RESTORE, currentOwner) || phrase.trim() != "استعادة" || !passwordProvided) return null
        val bytes = restoreBytes ?: return null
        val pass = restorePassphrase
        val recoveryPass = if (pass.length < 6) safetyPass else pass
        if (recoveryPass.length < 6) return null
        restoreBytes = null; restorePassphrase = ""
        mutableState.value = state.value.copy(phase = BackupPhase.RESTORING, summary = "", needsSeparatePass = false)
        return RestoreWork(request, bytes, pass, recoveryPass)
    }

    fun finish(request: BackupRequest, currentOwner: Pair<String, Long>?): Boolean {
        if (!matches(request, BackupPhase.RUNNING, currentOwner)) return false
        resetOperation(); return true
    }

    /** Successful restore invalidates the old session itself. Only the original token can finish. */
    fun finishRestore(request: BackupRequest): Boolean {
        if (!matches(request, BackupPhase.RESTORING, request.owner)) return false
        resetOperation(); return true
    }

    fun cancel(request: BackupRequest) {
        if (state.value.request === request && state.value.phase in setOf(BackupPhase.PASSPHRASE, BackupPhase.PICKER, BackupPhase.CONFIRM_RESTORE)) resetOperation()
    }

    private fun resetOperation() {
        pendingPassphrase = ""; restorePassphrase = ""
        restoreBytes?.fill(0)
        restoreBytes = null
        mutableState.value = BackupUiState(canExportFullBackup = state.value.canExportFullBackup)
    }
    fun clearView() { owner = null; resetOperation(); mutableState.value = BackupUiState() }
    override fun onCleared() { clearView(); super.onCleared() }
}
