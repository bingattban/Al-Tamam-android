package com.altamam.app.ui.state

import androidx.lifecycle.ViewModel
import com.altamam.app.model.*
import com.altamam.app.util.DateUtils
import java.time.LocalDate
import java.time.YearMonth
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

internal data class CorrectionUiState(
    val employees: List<Employee> = emptyList(),
    val statuses: List<AttendanceStatus> = emptyList(),
    val selectedEmployeeIndex: Int = 0,
    val statusIndex: Int = 0,
    val startDateStr: String,
    val endDateStr: String,
    val existingRecords: String = "",
    val reason: String = "",
    val exceptionalMode: Boolean = false,
    val canExceptional: Boolean = false,
    val loading: Boolean = true,
    val approvalBusy: Boolean = false
) {
    val busy: Boolean get() = loading || approvalBusy
}

internal data class CorrectionRangeRequest(val token: Long, val employeeId: String, val start: String, val end: String)
internal data class CorrectionRequest(val employeeId: String, val statusId: String, val start: String, val end: String,
    val reason: String, val exceptional: Boolean, val owner: Pair<String, Long>)

/** Main-thread presentation state. The Activity owns session-bound IO; the repository owns all business rules. */
internal class CorrectionViewModel(private val today: () -> LocalDate) : ViewModel() {
    private fun initial(): CorrectionUiState = today().let { CorrectionUiState(startDateStr = DateUtils.formatDate(it.minusDays(2)), endDateStr = DateUtils.formatDate(it)) }
    private val mutableState = MutableStateFlow(initial())
    val state: StateFlow<CorrectionUiState> = mutableState.asStateFlow()
    private var owner: Pair<String, Long>? = null
    private var loadGeneration = 0L
    private var rangeGeneration = 0L
    private var pending: CorrectionRequest? = null
    private var acceptedSignature: String? = null
    private var committing = false

    fun openView(user: UserAccount) {
        clearView()
        if (!user.isActive) return
        owner = user.sessionOwnerId to user.authVersion
        mutableState.value = state.value.copy(canExceptional = user.role == UserRole.SUPER_ADMIN && user.isProtectedRoot)
    }
    fun beginLoad(): Long? {
        if (owner == null || state.value.approvalBusy) return null
        rangeGeneration++
        mutableState.value = state.value.copy(loading = true, existingRecords = "")
        return ++loadGeneration
    }
    fun finishLoad(token: Long, result: Result<Pair<List<Employee>, List<AttendanceStatus>>>): Boolean {
        if (owner == null || token != loadGeneration) return false
        loadGeneration++
        mutableState.value = result.fold({ (employees, statuses) ->
            state.value.copy(employees = employees.toList(), statuses = statuses.filter { !it.isSmartPending && !it.isArchived }, selectedEmployeeIndex = 0, statusIndex = 0, loading = false)
        }, { state.value.copy(employees = emptyList(), statuses = emptyList(), loading = false, existingRecords = UserFacingErrors.message(it, "تعذر تحميل الخيارات")) })
        return result.isSuccess
    }
    private fun edit(change: (CorrectionUiState) -> CorrectionUiState): Boolean {
        if (owner == null || state.value.busy) return false
        val current = state.value
        val next = change(current)
        if (next == current) return false
        mutableState.value = next
        return true
    }
    private fun editRange(change: (CorrectionUiState) -> CorrectionUiState): Boolean {
        if (!edit(change)) return false
        rangeGeneration++
        mutableState.value = state.value.copy(existingRecords = "جار تحميل السجلات...")
        return true
    }
    fun selectEmployee(index: Int): Boolean = editRange { if (index in it.employees.indices) it.copy(selectedEmployeeIndex = index) else it }
    fun startDate(value: String): Boolean = editRange { it.copy(startDateStr = value) }
    fun endDate(value: String): Boolean = editRange { it.copy(endDateStr = value) }
    fun selectStatus(index: Int) { edit { if (index in it.statuses.indices) it.copy(statusIndex = index) else it } }
    fun reason(value: String) { edit { it.copy(reason = value) } }
    fun exceptional(value: Boolean) { edit { if (it.canExceptional) it.copy(exceptionalMode = value) else it } }

    fun beginRange(): CorrectionRangeRequest? {
        val s = state.value
        if (owner == null || s.busy) return null
        val employee = s.employees.getOrNull(s.selectedEmployeeIndex) ?: return null
        mutableState.value = s.copy(existingRecords = "جار تحميل السجلات...")
        return CorrectionRangeRequest(++rangeGeneration, employee.id, s.startDateStr, s.endDateStr)
    }
    fun finishRange(request: CorrectionRangeRequest, result: Result<List<Pair<DailyAttendance, AttendanceStatus>>>): Boolean {
        if (owner == null || request.token != rangeGeneration) return false
        rangeGeneration++
        val text = result.fold({ records ->
            if (records.isEmpty()) "لا توجد سجلات مقيدة في هذه الفترة." else
                records.joinToString("\n") { (rec, st) -> "• ${rec.attendanceDate}: ${st.name} (${st.symbol}) — ${rec.approvedByName ?: "النظام"}" }
        }, { UserFacingErrors.message(it, "تعذر تحميل سجلات الفترة") })
        mutableState.value = state.value.copy(existingRecords = text)
        return true
    }
    fun beginPreview(currentOwner: Pair<String, Long>?): CorrectionRequest? {
        val s = state.value
        val bound = owner ?: return null
        if (s.busy || currentOwner != bound || (s.exceptionalMode && !s.canExceptional)) return null
        val employee = s.employees.getOrNull(s.selectedEmployeeIndex) ?: return null
        val status = s.statuses.getOrNull(s.statusIndex) ?: return null
        val request = CorrectionRequest(employee.id, status.id, s.startDateStr, s.endDateStr, s.reason, s.exceptionalMode, bound)
        pending = request; acceptedSignature = null; committing = false
        mutableState.value = s.copy(approvalBusy = true)
        return request
    }
    fun isPending(request: CorrectionRequest): Boolean = owner == request.owner && pending === request && !committing
    fun acceptPreview(request: CorrectionRequest, impact: CorrectionImpactPreview): String? {
        if (!isPending(request) || acceptedSignature != null || impact.signature.isBlank()) return null
        // Dates have already passed the repository's authoritative validation.
        val startMonth = YearMonth.from(DateUtils.parseDate(request.start))
        val endMonth = YearMonth.from(DateUtils.parseDate(request.end))
        val reference = today()
        val stateLabel = if (startMonth == endMonth) DateUtils.getMonthArchiveState(startMonth, reference).arabicLabel else "${DateUtils.getMonthArchiveState(startMonth, reference).arabicLabel} / ${DateUtils.getMonthArchiveState(endMonth, reference).arabicLabel}"
        acceptedSignature = impact.signature
        return buildString {
            append("الشهر: $stateLabel\n")
            if (request.exceptional) append("استدراك استثنائي لشهر مغلق — السبب: ${request.reason}\n")
            append("الأيام المحددة: ${impact.selectedDays}\n")
            append("الأيام الآلية التي ستُعاد: ${impact.changedDerivedDays}\n")
            append("السجلات الناقصة التي سيُستكمل تسجيلها: ${impact.filledMissingDays}\n")
            if (impact.firstAffectedDate != null) append("أثر لاحق: ${impact.firstAffectedDate} إلى ${impact.lastAffectedDate}\n")
            if (impact.protectedNextDate != null) append("يتوقف التسلسل عند اعتماد محفوظ أو منحة بتاريخ ${impact.protectedNextDate}\n")
            append("لن تتغير الموافقات اليدوية اللاحقة أو الإجازات والأذونات المعتمدة.\nهل تعتمد الاستدراك بالبيانات المعروضة؟")
        }
    }
    fun cancelPreview(request: CorrectionRequest) { if (isPending(request)) resetApproval() }
    fun beginCommit(request: CorrectionRequest, signature: String, currentOwner: Pair<String, Long>?): Boolean {
        if (!isPending(request) || currentOwner != request.owner || signature.isBlank() || acceptedSignature != signature) return false
        committing = true
        return true
    }
    fun finishCommit(request: CorrectionRequest): Boolean {
        if (owner != request.owner || pending !== request || !committing) return false
        resetApproval()
        return true
    }
    private fun resetApproval() {
        pending = null; acceptedSignature = null; committing = false
        mutableState.value = state.value.copy(approvalBusy = false)
    }
    fun clearView() {
        owner = null; loadGeneration++; rangeGeneration++; pending = null; acceptedSignature = null; committing = false
        mutableState.value = initial()
    }
    override fun onCleared() { clearView(); super.onCleared() }
}
