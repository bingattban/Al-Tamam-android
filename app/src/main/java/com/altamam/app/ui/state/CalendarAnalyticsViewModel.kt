package com.altamam.app.ui.state

import androidx.lifecycle.ViewModel
import com.altamam.app.model.*
import com.altamam.app.util.DateUtils
import java.time.YearMonth
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

internal data class CalendarAnalyticsUiState(
    val selectedMonth: YearMonth = YearMonth.from(DateUtils.today()),
    val employees: List<Employee> = emptyList(), val shifts: List<Shift> = emptyList(),
    val selectedEmpIndex: Int = 0, val selectedCalendarShiftId: String? = null,
    val selectedAnalyticsShiftId: String? = null, val selectedAnalyticsEmployeeId: String? = null,
    val compareStartA: String = DateUtils.formatDate(selectedMonth.atDay(1)), val compareEndA: String = DateUtils.todayStr(),
    val compareStartB: String = DateUtils.formatDate(selectedMonth.minusMonths(1).atDay(1)),
    val compareEndB: String = DateUtils.formatDate(selectedMonth.minusMonths(1).atEndOfMonth()),
    val individualRow: MonthlyEmployeeRow? = null, val shiftRows: List<MonthlyEmployeeRow> = emptyList(),
    val summaries: Pair<AnalyticsSummary, AnalyticsSummary>? = null,
    val calendarLoading: Boolean = true, val analyticsLoading: Boolean = true,
    val calendarError: String? = null, val analyticsError: String? = null
)
internal class OptionsRequest
internal class CalendarRequest(val month: YearMonth, val shiftId: String?, val employee: Employee?)
internal class AnalyticsRequest(val shift: String?, val employee: String?, val aStart: String, val aEnd: String, val bStart: String, val bEnd: String)

/** Main-thread presentation state. Queries remain in the authorized activity worker. */
internal class CalendarAnalyticsViewModel : ViewModel() {
    private val mutableState = MutableStateFlow(CalendarAnalyticsUiState())
    val state: StateFlow<CalendarAnalyticsUiState> = mutableState.asStateFlow()
    private var owner: Pair<String, Long>? = null
    private var options: OptionsRequest? = null
    private var calendar: CalendarRequest? = null
    private var analytics: AnalyticsRequest? = null
    fun openView(user: UserAccount) { clearView(); if (user.isActive) owner = user.sessionOwnerId to user.authVersion }
    fun beginOptions(): OptionsRequest? = if (owner == null) null else OptionsRequest().also { options = it }
    fun finishOptions(request: OptionsRequest, result: Result<Pair<List<Employee>, List<Shift>>>): Boolean {
        if (owner == null || options !== request) return false
        options = null
        mutableState.value = result.fold({ (people, shifts) -> state.value.copy(employees = people.toList(), shifts = shifts.toList()) }, {
            val message = UserFacingErrors.message(it, "تعذر تحميل الخيارات")
            state.value.copy(calendarLoading = false, analyticsLoading = false, calendarError = message, analyticsError = message)
        })
        return true
    }
    fun changeCalendar(update: (CalendarAnalyticsUiState) -> CalendarAnalyticsUiState) {
        if (owner == null) return
        calendar = null
        mutableState.value = update(state.value).copy(calendarLoading = true, calendarError = null, individualRow = null, shiftRows = emptyList())
    }
    fun changeAnalytics(update: (CalendarAnalyticsUiState) -> CalendarAnalyticsUiState) {
        if (owner == null) return
        analytics = null
        mutableState.value = update(state.value).copy(analyticsLoading = true, analyticsError = null, summaries = null)
    }
    fun beginCalendar(): CalendarRequest? {
        if (owner == null) return null
        val s = state.value
        val emp = s.employees.getOrNull(s.selectedEmpIndex)
        mutableState.value = s.copy(calendarLoading = true, calendarError = null, individualRow = null, shiftRows = emptyList())
        if (s.selectedCalendarShiftId == null && emp == null) {
            calendar = null
            mutableState.value = state.value.copy(calendarLoading = false, calendarError = "لا يوجد أفراد لعرض التقويم")
            return null
        }
        return CalendarRequest(s.selectedMonth, s.selectedCalendarShiftId, emp).also { calendar = it }
    }
    fun finishCalendar(request: CalendarRequest, result: Result<List<MonthlyEmployeeRow>>): Boolean {
        if (owner == null || calendar !== request) return false
        calendar = null
        mutableState.value = result.fold({ rows -> state.value.copy(calendarLoading = false,
            individualRow = if (request.shiftId == null) rows.singleOrNull() else null,
            shiftRows = if (request.shiftId != null) rows.toList() else emptyList()) }, {
            state.value.copy(calendarLoading = false, calendarError = UserFacingErrors.message(it, "تعذر تحميل التقويم"))
        })
        return true
    }
    fun beginAnalytics(): AnalyticsRequest? {
        if (owner == null) return null
        val s = state.value
        mutableState.value = s.copy(analyticsLoading = true, analyticsError = null, summaries = null)
        return AnalyticsRequest(s.selectedAnalyticsShiftId, s.selectedAnalyticsEmployeeId, s.compareStartA, s.compareEndA, s.compareStartB, s.compareEndB).also { analytics = it }
    }
    fun finishAnalytics(request: AnalyticsRequest, result: Result<Pair<AnalyticsSummary, AnalyticsSummary>>): Boolean {
        if (owner == null || analytics !== request) return false
        analytics = null
        mutableState.value = result.fold({ state.value.copy(analyticsLoading = false, summaries = it) }, {
            state.value.copy(analyticsLoading = false, analyticsError = UserFacingErrors.message(it, "تعذر حساب البيانات للفترة المحددة"))
        })
        return true
    }
    fun clearView() { owner = null; options = null; calendar = null; analytics = null; mutableState.value = CalendarAnalyticsUiState() }
    override fun onCleared() { clearView(); super.onCleared() }
}
