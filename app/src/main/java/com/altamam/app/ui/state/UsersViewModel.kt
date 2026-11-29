package com.altamam.app.ui.state

import androidx.lifecycle.ViewModel
import com.altamam.app.model.Employee
import com.altamam.app.model.UserAccount
import com.altamam.app.model.UserRole
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

internal class UsersLoad
internal class UserEditorRequest(val target: UserAccount?, val owner: Pair<String, Long>, val reset: Boolean)
internal class UserEditor(val request: UserEditorRequest, val people: List<Employee>) {
    val target get() = request.target
    val owner get() = request.owner
    val reset get() = request.reset
}
internal class UserDeleteConfirmation(val target: UserAccount, val owner: Pair<String, Long>)
internal enum class UserAction { SAVE, TOGGLE, DELETE }
internal class UserOperation(val action: UserAction, val owner: Pair<String, Long>)
internal data class UsersUiState(
    val users: List<UserAccount> = emptyList(),
    val activeEmps: Map<String, Employee> = emptyMap(),
    val loading: Boolean = true,
    val busy: Boolean = false,
    val editor: UserEditor? = null,
    val deletion: UserDeleteConfirmation? = null
)

/** Main-thread state only; credentials never enter StateFlow. Repository owns authorization and writes. */
internal class UsersViewModel : ViewModel() {
    private val mutableState = MutableStateFlow(UsersUiState())
    val state: StateFlow<UsersUiState> = mutableState.asStateFlow()
    private var actor: UserAccount? = null
    private var load: UsersLoad? = null
    private var opening: UserEditorRequest? = null
    private var operation: UserOperation? = null
    private val owner get() = actor?.let { it.sessionOwnerId to it.authVersion }

    fun openView(user: UserAccount) {
        clearView()
        if (user.isActive && (user.role == UserRole.SUPER_ADMIN || user.role == UserRole.ADMIN)) actor = user
    }
    fun canManage(target: UserAccount): Boolean {
        if (target !in state.value.users || target.isProtectedRoot || target.role == UserRole.SUPER_ADMIN) return false
        return when (actor?.role) {
            UserRole.SUPER_ADMIN -> true
            UserRole.ADMIN -> target.role == UserRole.SUPERVISOR
            else -> false
        }
    }
    fun beginLoad(): UsersLoad? {
        val s = state.value
        if (owner == null || s.busy || s.editor != null || s.deletion != null) return null
        mutableState.value = s.copy(loading = true)
        return UsersLoad().also { load = it }
    }
    fun finishLoad(request: UsersLoad, result: Result<Pair<List<UserAccount>, Map<String, Employee>>>): Boolean {
        if (owner == null || load !== request) return false
        load = null
        mutableState.value = result.fold({ (users, people) ->
            state.value.copy(users = users.toList(), activeEmps = people.toMap(), loading = false)
        }, { state.value.copy(users = emptyList(), activeEmps = emptyMap(), loading = false) })
        return true
    }
    private fun idle(currentOwner: Pair<String, Long>?): Boolean {
        val s = state.value
        return owner != null && owner == currentOwner && !s.loading && !s.busy && s.editor == null && s.deletion == null
    }
    fun beginEditor(target: UserAccount?, reset: Boolean, currentOwner: Pair<String, Long>?): UserEditorRequest? {
        if (!idle(currentOwner) || (reset && target == null) || (target != null && !canManage(target))) return null
        return UserEditorRequest(target, owner!!, reset).also {
            opening = it; mutableState.value = state.value.copy(busy = true)
        }
    }
    fun finishEditor(request: UserEditorRequest, result: Result<List<Employee>>): Boolean {
        if (owner != request.owner || opening !== request) return false
        opening = null
        mutableState.value = state.value.copy(busy = false,
            editor = result.getOrNull()?.let { UserEditor(request, it.toList()) })
        return true
    }
    fun closeEditor(request: UserEditor) {
        if (!state.value.busy && state.value.editor === request) mutableState.value = state.value.copy(editor = null)
    }
    private fun start(action: UserAction, currentOwner: Pair<String, Long>?): UserOperation? {
        val bound = owner ?: return null
        if (bound != currentOwner || state.value.loading || state.value.busy) return null
        return UserOperation(action, bound).also { operation = it; mutableState.value = state.value.copy(busy = true) }
    }
    fun beginSave(request: UserEditor, role: UserRole, currentOwner: Pair<String, Long>?): UserOperation? {
        if (state.value.editor !== request || request.owner != currentOwner || role == UserRole.SUPER_ADMIN) return null
        if (request.target?.let { !canManage(it) || it.role != role } == true) return null
        return start(UserAction.SAVE, currentOwner)
    }
    fun beginToggle(target: UserAccount, currentOwner: Pair<String, Long>?): UserOperation? =
        if (idle(currentOwner) && canManage(target)) start(UserAction.TOGGLE, currentOwner) else null
    fun beginDeleteConfirmation(target: UserAccount, currentOwner: Pair<String, Long>?): UserDeleteConfirmation? {
        if (!idle(currentOwner) || !canManage(target)) return null
        return UserDeleteConfirmation(target, owner!!).also { mutableState.value = state.value.copy(deletion = it) }
    }
    fun cancelDeletion(request: UserDeleteConfirmation) {
        if (state.value.deletion === request && !state.value.busy) mutableState.value = state.value.copy(deletion = null)
    }
    fun beginDelete(request: UserDeleteConfirmation, currentOwner: Pair<String, Long>?): UserOperation? {
        if (state.value.deletion !== request || request.owner != currentOwner || !canManage(request.target)) return null
        val token = start(UserAction.DELETE, currentOwner) ?: return null
        mutableState.value = state.value.copy(deletion = null)
        return token
    }
    fun finishMutation(token: UserOperation, success: Boolean): Boolean {
        if (owner != token.owner || operation !== token) return false
        operation = null
        val s = state.value
        mutableState.value = s.copy(busy = false, loading = success,
            editor = if (success && token.action == UserAction.SAVE) null else s.editor)
        return true
    }
    fun clearView() {
        actor = null; load = null; opening = null; operation = null
        mutableState.value = UsersUiState()
    }
    override fun onCleared() { clearView(); super.onCleared() }
}
