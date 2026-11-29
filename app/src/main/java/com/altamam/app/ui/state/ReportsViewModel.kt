package com.altamam.app.ui.state

import androidx.lifecycle.ViewModel
import com.altamam.app.model.Employee
import com.altamam.app.model.EmployeePeriodReport
import com.altamam.app.model.UserAccount
import com.altamam.app.util.DateUtils
import com.altamam.app.util.QuickAttendanceParser
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

internal class ReportSelectionRequest(val from: String, val to: String)
internal class ReportRequest(val ids: List<String>, val from: String, val to: String, val owner: Pair<String, Long>)
internal class PdfSnapshot(val reports: List<EmployeePeriodReport>, val userId: String, val authVersion: Long)
internal data class ReportsUiState(
    val employees: List<Employee> = emptyList(), val selectedIds: Set<String> = emptySet(),
    val startDateStr: String = DateUtils.formatDate(DateUtils.today().withDayOfMonth(1)),
    val endDateStr: String = DateUtils.todayStr(), val selectionLoading: Boolean = true,
    val reportBusy: Boolean = false, val reportPreview: PdfSnapshot? = null,
    val searchQuery: String = ""
) {
    fun visibleEmployees(): List<Employee> {
        val query = QuickAttendanceParser.normalize(searchQuery)
        if (query.isEmpty()) return employees
        val terms = query.split(' ')
        return employees.filter { emp ->
            val text = QuickAttendanceParser.normalize("${emp.fullName} ${emp.employeeCode} ${emp.rank} ${emp.shiftName}")
            terms.all { text.contains(it, ignoreCase = true) }
        }
    }
}

/** Main-thread presentation state; the repository owns authorization and historical calculations. */
internal class ReportsViewModel : ViewModel() {
    private val mutableState = MutableStateFlow(ReportsUiState())
    val state: StateFlow<ReportsUiState> = mutableState.asStateFlow()
    private var owner: Pair<String, Long>? = null
    private var selection: ReportSelectionRequest? = null
    private var report: ReportRequest? = null
    fun openView(user: UserAccount) { clearView(); if (user.isActive) owner = user.sessionOwnerId to user.authVersion }
    private fun idle() = owner != null && !state.value.selectionLoading && !state.value.reportBusy && state.value.reportPreview == null
    fun beginSelection(from: String = state.value.startDateStr, to: String = state.value.endDateStr): ReportSelectionRequest? {
        if (owner == null || state.value.reportBusy || state.value.reportPreview != null) return null
        mutableState.value = state.value.copy(startDateStr = from, endDateStr = to, selectionLoading = true)
        return ReportSelectionRequest(from, to).also { selection = it }
    }
    fun finishSelection(request: ReportSelectionRequest, result: Result<List<Employee>>): Boolean {
        if (owner == null || selection !== request) return false
        selection = null
        val employees = result.getOrNull()?.toList().orEmpty()
        mutableState.value = state.value.copy(employees = employees, selectedIds = state.value.selectedIds.intersect(employees.map { it.id }.toSet()), selectionLoading = false)
        return true
    }
    fun search(query: String) {
        if (idle()) mutableState.value = state.value.copy(searchQuery = query)
    }
    fun toggleVisible() {
        if (!idle()) return
        val s = state.value
        val visible = s.visibleEmployees().map { it.id }.toSet()
        if (visible.isEmpty()) return
        val next = if (visible.all { it in s.selectedIds }) s.selectedIds - visible else s.selectedIds + visible
        mutableState.value = s.copy(selectedIds = next)
    }
    fun toggleAll() {
        if (!idle()) return
        val s = state.value
        mutableState.value = s.copy(selectedIds = if (s.selectedIds.size == s.employees.size) emptySet() else s.employees.map { it.id }.toSet())
    }
    fun select(id: String, checked: Boolean) {
        if (!idle() || state.value.employees.none { it.id == id }) return
        val s = state.value
        mutableState.value = s.copy(selectedIds = if (checked) s.selectedIds + id else s.selectedIds - id)
    }
    fun beginReport(currentOwner: Pair<String, Long>?): ReportRequest? {
        val bound = owner ?: return null
        val s = state.value
        if (bound != currentOwner || !idle() || s.selectedIds.isEmpty()) return null
        return ReportRequest(s.selectedIds.toList(), s.startDateStr, s.endDateStr, bound).also {
            report = it; mutableState.value = s.copy(reportBusy = true)
        }
    }
    fun finishReport(request: ReportRequest, result: Result<List<EmployeePeriodReport>>): Boolean {
        if (owner != request.owner || report !== request) return false
        report = null
        val reports = result.getOrNull()?.toList().orEmpty()
        mutableState.value = state.value.copy(reportBusy = false, reportPreview = if (reports.isEmpty()) null else PdfSnapshot(reports, request.owner.first, request.owner.second))
        return true
    }
    fun closePreview(snapshot: PdfSnapshot) { if (state.value.reportPreview === snapshot) mutableState.value = state.value.copy(reportPreview = null) }
    fun clearView() { owner = null; selection = null; report = null; mutableState.value = ReportsUiState() }
    override fun onCleared() { clearView(); super.onCleared() }
}
