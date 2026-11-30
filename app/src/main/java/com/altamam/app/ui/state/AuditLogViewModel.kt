package com.altamam.app.ui.state

import androidx.lifecycle.ViewModel
import com.altamam.app.model.AuditLogEntry
import com.altamam.app.model.UserAccount
import com.altamam.app.model.UserRole
import com.altamam.app.model.UserFacingErrors
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

internal class AuditLoad(val query: String, val owner: Pair<String, Long>)
internal class AuditDeletion(val entry: AuditLogEntry, val owner: Pair<String, Long>)
internal class AuditDeleteOperation(val confirmation: AuditDeletion)
internal data class AuditLogUiState(
    val searchQuery: String = "",
    val logs: List<AuditLogEntry> = emptyList(),
    val loading: Boolean = true,
    val canDelete: Boolean = false,
    val deletion: AuditDeletion? = null,
    val deleting: Boolean = false,
    val error: String? = null,
    val deletionError: String? = null
)

/** Main-thread state machine. Only one read runs at a time; writes and authorization stay in the repository. */
internal class AuditLogViewModel : ViewModel() {
    private val mutableState = MutableStateFlow(AuditLogUiState())
    val state: StateFlow<AuditLogUiState> = mutableState.asStateFlow()
    private var owner: Pair<String, Long>? = null
    private var load: AuditLoad? = null
    private var operation: AuditDeleteOperation? = null

    fun openView(user: UserAccount) {
        clearView()
        if (!user.isActive) return
        owner = user.sessionOwnerId to user.authVersion
        mutableState.value = AuditLogUiState(canDelete = user.role == UserRole.SUPER_ADMIN && user.isProtectedRoot)
    }

    fun search(query: String, currentOwner: Pair<String, Long>?): AuditLoad? {
        val bound = owner ?: return null
        val s = state.value
        if (bound != currentOwner || s.deletion != null || s.deleting) return null
        mutableState.value = s.copy(searchQuery = query, loading = true, error = null)
        if (load != null) return null
        return AuditLoad(query, bound).also { load = it }
    }

    /** Returns a follow-up request only when the query changed while a read was running. */
    fun finishLoad(request: AuditLoad, result: Result<List<AuditLogEntry>>): AuditLoad? {
        if (owner != request.owner || load !== request) return null
        load = null
        val s = state.value
        if (s.searchQuery != request.query) return search(s.searchQuery, request.owner)
        mutableState.value = result.fold(
            { s.copy(logs = it.toList(), loading = false, error = null) },
            { s.copy(logs = emptyList(), loading = false, error = UserFacingErrors.message(it, "تعذر تحميل سجل العمليات")) }
        )
        return null
    }

    fun requestDeletion(entry: AuditLogEntry, currentOwner: Pair<String, Long>?): AuditDeletion? {
        val bound = owner ?: return null
        val s = state.value
        if (bound != currentOwner || !s.canDelete || s.loading || s.deleting || s.deletion != null || entry !in s.logs) return null
        return AuditDeletion(entry, bound).also {
            mutableState.value = s.copy(deletion = it, deletionError = null)
        }
    }

    fun cancelDeletion(request: AuditDeletion) {
        val s = state.value
        if (s.deletion === request && !s.deleting) mutableState.value = s.copy(deletion = null, deletionError = null)
    }

    fun beginDeletion(request: AuditDeletion, currentOwner: Pair<String, Long>?, passwordProvided: Boolean): AuditDeleteOperation? {
        val s = state.value
        if (!passwordProvided || owner != request.owner || owner != currentOwner || !s.canDelete || s.loading || s.deleting || s.deletion !== request || request.entry !in s.logs) return null
        return AuditDeleteOperation(request).also {
            operation = it
            mutableState.value = s.copy(deleting = true, deletionError = null)
        }
    }

    fun finishDeletion(token: AuditDeleteOperation, result: Result<Unit>): AuditLoad? {
        if (owner != token.confirmation.owner || operation !== token) return null
        operation = null
        val s = state.value
        if (result.isFailure) {
            mutableState.value = s.copy(deleting = false, deletionError = UserFacingErrors.message(result.exceptionOrNull()!!, "تعذر حذف سجل العملية"))
            return null
        }
        mutableState.value = s.copy(deleting = false, deletion = null, deletionError = null, logs = s.logs.filterNot { it.id == token.confirmation.entry.id }, loading = true)
        return search(s.searchQuery, token.confirmation.owner)
    }

    fun clearView() {
        owner = null; load = null; operation = null
        mutableState.value = AuditLogUiState()
    }
    override fun onCleared() { clearView(); super.onCleared() }
}
