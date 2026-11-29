package com.altamam.app.ui.state

import androidx.lifecycle.ViewModel
import com.altamam.app.model.Employee
import com.altamam.app.model.Shift
import com.altamam.app.model.UserAccount
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

internal class Editor(val emp: Employee?, val options: List<Shift>, val owner: Pair<String, Long>)
internal class Selection(val people: List<Employee>, val rejoin: Boolean, val owner: Pair<String, Long>)
internal data class PersonnelLoad(val token: Long, val query: String)
internal class PersonnelOperation(val owner: Pair<String, Long>)
internal data class PersonnelUiState(
    val employees: List<Employee> = emptyList(),
    val shifts: List<Shift> = emptyList(),
    val searchQuery: String = "",
    val loading: Boolean = true,
    val mutationBusy: Boolean = false,
    val editor: Editor? = null,
    val selection: Selection? = null
)

/** Main-thread presentation state; IO and authoritative authorization remain in the activity/repository. */
internal class PersonnelViewModel : ViewModel() {
    private val mutableState = MutableStateFlow(PersonnelUiState())
    val state: StateFlow<PersonnelUiState> = mutableState.asStateFlow()
    private var owner: Pair<String, Long>? = null
    private var generation = 0L
    private var operation: PersonnelOperation? = null
    private var committing = false

    fun openView(user: UserAccount) {
        clearView()
        if (user.isActive) owner = user.sessionOwnerId to user.authVersion
    }
    fun search(query: String): Boolean {
        if (owner == null || state.value.mutationBusy || state.value.searchQuery == query) return false
        generation++
        mutableState.value = state.value.copy(searchQuery = query, loading = true)
        return true
    }
    fun beginLoad(): PersonnelLoad? {
        if (owner == null || state.value.mutationBusy) return null
        mutableState.value = state.value.copy(loading = true)
        return PersonnelLoad(++generation, state.value.searchQuery)
    }
    fun finishLoad(request: PersonnelLoad, result: Result<Pair<List<Shift>, List<Employee>>>): Boolean {
        if (owner == null || request.token != generation) return false
        generation++
        mutableState.value = result.fold({ (shifts, employees) ->
            state.value.copy(shifts = shifts.toList(), employees = employees.toList(), loading = false)
        }, { state.value.copy(shifts = emptyList(), employees = emptyList(), loading = false) })
        return true
    }
    fun openEditor(emp: Employee?, currentOwner: Pair<String, Long>?): Boolean {
        val bound = owner ?: return false
        val s = state.value
        if (currentOwner != bound || s.loading || s.mutationBusy || s.editor != null || s.selection != null) return false
        if (emp != null && s.employees.none { it.id == emp.id && it.version == emp.version }) return false
        val options = s.shifts.filter { !it.isDefaultUnassigned || it.id == emp?.shiftId }
        if (options.isEmpty()) return false
        mutableState.value = s.copy(editor = Editor(emp, options, bound))
        return true
    }
    fun closeEditor() { if (!state.value.mutationBusy) mutableState.value = state.value.copy(editor = null) }
    fun closeSelection() { if (!state.value.mutationBusy) mutableState.value = state.value.copy(selection = null) }
    fun beginEditorReview(request: Editor, currentOwner: Pair<String, Long>?): PersonnelOperation? {
        if (state.value.editor !== request || request.owner != currentOwner) return null
        return beginOperation(currentOwner)
    }
    fun beginSelectionLoad(currentOwner: Pair<String, Long>?): PersonnelOperation? {
        if (state.value.editor != null || state.value.selection != null) return null
        return beginOperation(currentOwner)
    }
    fun finishSelectionLoad(token: PersonnelOperation, people: List<Employee>?, rejoin: Boolean): Boolean {
        if (!isPending(token)) return false
        val selection = people?.takeIf { it.isNotEmpty() }?.let { Selection(it.toList(), rejoin, token.owner) }
        resetOperation()
        mutableState.value = state.value.copy(selection = selection)
        return true
    }
    fun beginMembership(request: Selection, people: List<Employee>, currentOwner: Pair<String, Long>?): PersonnelOperation? {
        if (state.value.selection !== request || request.owner != currentOwner || people.isEmpty() ||
            (request.rejoin && people.size != 1) || people.map { it.id }.distinct().size != people.size ||
            people.any { candidate -> request.people.none { it.id == candidate.id && it.version == candidate.version } }) return null
        val token = beginOperation(currentOwner) ?: return null
        mutableState.value = state.value.copy(selection = null)
        return token
    }
    private fun beginOperation(currentOwner: Pair<String, Long>?): PersonnelOperation? {
        val bound = owner ?: return null
        if (currentOwner != bound || state.value.loading || state.value.mutationBusy) return null
        val token = PersonnelOperation(bound)
        operation = token; committing = false
        mutableState.value = state.value.copy(mutationBusy = true)
        return token
    }
    fun isPending(token: PersonnelOperation): Boolean = owner == token.owner && operation === token && !committing
    fun acceptEditorReview(token: PersonnelOperation, request: Editor): Boolean {
        if (!isPending(token) || state.value.editor !== request) return false
        mutableState.value = state.value.copy(editor = null)
        return true
    }
    fun beginCommit(token: PersonnelOperation, currentOwner: Pair<String, Long>?): Boolean {
        if (!isPending(token) || currentOwner != token.owner || state.value.editor != null || state.value.selection != null) return false
        committing = true
        return true
    }
    fun finishCommit(token: PersonnelOperation): Boolean {
        if (owner != token.owner || operation !== token || !committing) return false
        resetOperation(); return true
    }
    fun cancelOperation(token: PersonnelOperation) { if (isPending(token)) resetOperation() }
    private fun resetOperation() {
        operation = null; committing = false
        mutableState.value = state.value.copy(mutationBusy = false)
    }
    fun clearView() {
        owner = null; generation++; operation = null; committing = false
        mutableState.value = PersonnelUiState()
    }
    override fun onCleared() { clearView(); super.onCleared() }
}
