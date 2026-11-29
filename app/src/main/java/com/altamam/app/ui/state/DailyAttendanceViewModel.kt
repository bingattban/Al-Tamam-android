package com.altamam.app.ui.state

import androidx.lifecycle.ViewModel
import com.altamam.app.model.*
import com.altamam.app.util.QuickAttendanceParser
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

internal data class DailyUiState(
    val allEmployees: List<Employee> = emptyList(),
    val selectableStatuses: List<AttendanceStatus> = emptyList(),
    val shifts: List<Shift> = emptyList(),
    val selectedEmployeeIds: Set<String> = emptySet(),
    val startDateStr: String,
    val endDateStr: String,
    val searchQuery: String = "",
    val selectedStatusIndex: Int = 0,
    val reasonText: String = "",
    val selectedLeaveScopeShiftId: String? = null,
    val selectedFullShiftId: String? = null,
    val dataError: String? = null,
    val dataLoading: Boolean = true,
    val approvalBusy: Boolean = false
) {
    val filtered: List<Employee> get() {
        val q = QuickAttendanceParser.normalize(searchQuery).lowercase()
        if (q.isEmpty()) return allEmployees
        fun matches(value: String) = QuickAttendanceParser.normalize(value).lowercase().contains(q)
        return allEmployees.filter { matches(it.fullName) || matches(it.employeeCode) || matches(it.shiftName) }
    }
}

internal data class DailyApprovalRequest(
    val ids: List<String>, val statusId: String, val start: String, val end: String,
    val reason: String, val scopeShiftId: String?, val owner: Pair<String, Long>,
    val fullShiftId: String? = null
)

/** Main-thread state machine. The host retains owner-bound IO and transaction authority. */
internal class DailyAttendanceViewModel(
    private val today: () -> String,
    private val leaveId: String,
    private val permissionId: String
) : ViewModel() {
    private fun initial(): DailyUiState = today().let { DailyUiState(startDateStr = it, endDateStr = it) }
    private val mutableState = MutableStateFlow(initial())
    val state: StateFlow<DailyUiState> = mutableState.asStateFlow()
    private var loadGeneration = 0L
    private var pending: DailyApprovalRequest? = null
    private var confirmedSignature: String? = null
    private var committing = false
    private var closed = false

    fun beginLoad(): Long? {
        if (closed || state.value.approvalBusy) return null
        mutableState.value = state.value.copy(dataLoading = true, dataError = null)
        return ++loadGeneration
    }

    fun finishLoad(token: Long, result: Result<Triple<List<Employee>, List<AttendanceStatus>, List<Shift>>>) {
        if (closed || token != loadGeneration) return
        // Consume the token so duplicate delivery cannot reset the form.
        loadGeneration++
        mutableState.value = result.fold({ (employees, statuses, shifts) ->
            state.value.copy(allEmployees = employees.toList(), selectableStatuses = statuses.filter { !it.isSmartPending && !it.isArchived },
                shifts = shifts.toList(), selectedStatusIndex = 0, selectedLeaveScopeShiftId = null,
                selectedEmployeeIds = emptySet(), selectedFullShiftId = null, dataLoading = false, dataError = null)
        }, { state.value.copy(dataLoading = false, dataError = UserFacingErrors.message(it, "تعذر تحميل بيانات التمام")) })
    }

    private fun edit(change: (DailyUiState) -> DailyUiState) {
        val current = state.value
        if (!closed && !current.dataLoading && current.dataError == null && !current.approvalBusy) mutableState.value = change(current)
    }
    fun search(value: String) = edit { it.copy(searchQuery = value) }
    fun startDate(value: String) = edit { it.copy(startDateStr = value) }
    fun endDate(value: String) = edit { it.copy(endDateStr = value) }
    fun reason(value: String) = edit { it.copy(reasonText = value) }
    fun selectStatus(index: Int) = edit { s ->
        val status = s.selectableStatuses.getOrNull(index) ?: return@edit s
        s.copy(selectedStatusIndex = index, selectedLeaveScopeShiftId = if (status.id == leaveId) s.selectedLeaveScopeShiftId else null)
    }
    fun selectScope(id: String?) = edit { s ->
        if (s.selectableStatuses.getOrNull(s.selectedStatusIndex)?.id != leaveId || (id != null && s.shifts.none { it.id == id })) return@edit s
        s.copy(selectedLeaveScopeShiftId = id, selectedFullShiftId = if (id != null) null else s.selectedFullShiftId, selectedEmployeeIds = if (id != s.selectedLeaveScopeShiftId) emptySet() else s.selectedEmployeeIds)
    }
    fun selectEmployee(id: String, selected: Boolean) = edit { s ->
        if (s.selectedLeaveScopeShiftId != null || s.allEmployees.none { it.id == id }) return@edit s
        s.copy(selectedEmployeeIds = if (selected) s.selectedEmployeeIds + id else s.selectedEmployeeIds - id, selectedFullShiftId = null)
    }
    /** Selecting a shift replaces the previous selection, regardless of search. */
    fun selectFullShift(id: String?) = edit { s ->
        if (s.selectedLeaveScopeShiftId != null || (id != null && s.shifts.none { it.id == id })) return@edit s
        s.copy(selectedFullShiftId = id, selectedEmployeeIds = if (id == null) emptySet() else
            s.allEmployees.filter { it.isActive && it.shiftId == id }.map { it.id }.toSet())
    }
    fun clearSelection() = edit { it.copy(selectedEmployeeIds = emptySet(), selectedFullShiftId = null) }

    fun beginPreview(owner: Pair<String, Long>): DailyApprovalRequest? {
        val s = state.value
        if (closed || s.dataLoading || s.dataError != null || s.approvalBusy) return null
        val status = s.selectableStatuses.getOrNull(s.selectedStatusIndex) ?: return null
        val timed = status.id == leaveId || status.id == permissionId
        val scope = if (status.id == leaveId) s.selectedLeaveScopeShiftId else null
        val ids = s.allEmployees.filter { if (scope != null) it.shiftId == scope else it.id in s.selectedEmployeeIds }.map { it.id }
        if (ids.isEmpty()) return null
        val date = today()
        val request = DailyApprovalRequest(ids, status.id, if (timed) s.startDateStr else date, if (timed) s.endDateStr else date, s.reasonText.trim(), scope, owner, s.selectedFullShiftId)
        pending = request
        confirmedSignature = null
        committing = false
        mutableState.value = s.copy(approvalBusy = true)
        return request
    }

    /** Keep the form locked until the specific preview is confirmed or cancelled. */
    fun acceptPreview(request: DailyApprovalRequest, preview: DailyApprovalPreview): Boolean {
        if (closed || pending !== request || committing || confirmedSignature != null || preview.conflicts.isNotEmpty() || preview.signature.isBlank() ||
            preview.status.id != request.statusId || preview.members.map { it.id }.toSet() != request.ids.toSet()) return false
        confirmedSignature = preview.signature
        return true
    }
    fun isPending(request: DailyApprovalRequest): Boolean = !closed && pending === request && !committing
    fun cancelPreview(request: DailyApprovalRequest) {
        if (isPending(request)) resetApproval(false)
    }
    fun beginCommit(request: DailyApprovalRequest, signature: String, owner: Pair<String, Long>?): Boolean {
        if (!isPending(request) || owner != request.owner || signature.isBlank() || confirmedSignature != signature) return false
        committing = true
        return true
    }
    fun finishCommit(request: DailyApprovalRequest, success: Boolean): Boolean {
        if (closed || pending !== request || !committing) return false
        resetApproval(success)
        return true
    }
    private fun resetApproval(clear: Boolean) {
        pending = null; confirmedSignature = null; committing = false
        mutableState.value = state.value.copy(approvalBusy = false, selectedEmployeeIds = if (clear) emptySet() else state.value.selectedEmployeeIds, selectedFullShiftId = if (clear) null else state.value.selectedFullShiftId)
    }
    fun openView() { clearView(); closed = false }
    fun clearView() {
        closed = true; loadGeneration++; pending = null; confirmedSignature = null; committing = false
        mutableState.value = initial()
    }
    override fun onCleared() { clearView(); super.onCleared() }
}
