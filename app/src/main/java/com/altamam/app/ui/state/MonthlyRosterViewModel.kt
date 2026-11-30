package com.altamam.app.ui.state

import androidx.lifecycle.ViewModel
import com.altamam.app.model.DomainException
import com.altamam.app.model.MonthlyEmployeeRow
import com.altamam.app.model.MonthlyRosterPage
import com.altamam.app.model.Shift
import com.altamam.app.model.UserAccount
import com.altamam.app.model.UserFacingErrors
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.time.YearMonth
import java.util.concurrent.Future

internal const val MONTHLY_PAGE_SIZE = 50

internal data class MonthlyRosterUiState(
    val filters: TabStateStore.MonthlyFilterState = TabStateStore.MonthlyFilterState(),
    val shifts: List<Shift> = emptyList(),
    val rows: List<MonthlyEmployeeRow> = emptyList(),
    val totalCount: Int = 0,
    val loadedOwner: Pair<String, Long>? = null,
    val failure: String? = null
) {
    val loaded: Boolean get() = loadedOwner != null
}

internal data class MonthlyExportSnapshot(val month: YearMonth, val shiftId: String?, val searchQuery: String, val shiftLabel: String, val userId: String, val authVersion: Long)

/** Main-thread actions; debounced background reads; only the latest session-bound result is published. */
internal class MonthlyRosterViewModel(
    private val sessionOwner: () -> Pair<String, Long>?,
    private val requireActiveSession: () -> UserAccount,
    private val tabStateStore: TabStateStore,
    private val listShifts: () -> List<Shift>,
    private val readRoster: (YearMonth, String?, String, Int, Int) -> MonthlyRosterPage,
    private val submitRead: (Runnable) -> Future<*>,
    private val postMain: (Runnable) -> Unit,
    private val postMainDelayed: (Runnable, Long) -> Unit,
    private val removeMainCallbacks: (Runnable) -> Unit
) : ViewModel() {
    private val mutableState = MutableStateFlow(MonthlyRosterUiState())
    val state: StateFlow<MonthlyRosterUiState> = mutableState.asStateFlow()
    private var queryGeneration = 0L
    private var pendingLoad: Runnable? = null
    private var pendingQuery: Future<*>? = null
    private var boundOwner: Pair<String, Long>? = null
    private val pageSize = MONTHLY_PAGE_SIZE

    fun bindView() {
        clearView()
        bindOwner()
    }

    private fun bindOwner(): Pair<String, Long>? {
        val owner = sessionOwner()
        if (owner != boundOwner) {
            cancelPending()
            boundOwner = owner
            mutableState.value = MonthlyRosterUiState(filters = owner?.let(tabStateStore::getMonthlyFilters) ?: TabStateStore.MonthlyFilterState())
        }
        return owner
    }

    private fun persistFilters() {
        val owner = boundOwner ?: return
        if (sessionOwner() == owner) tabStateStore.saveMonthlyFilters(owner, mutableState.value.filters)
    }

    private fun cancelPending() {
        queryGeneration++
        pendingLoad?.let(removeMainCallbacks)
        pendingLoad = null
        pendingQuery?.cancel(false)
        pendingQuery = null
    }

    fun refresh(resetPage: Boolean = true) {
        val owner = bindOwner()
        val filters = mutableState.value.filters
        load(if (resetPage) filters.copy(page = 0) else filters, owner)
    }

    fun changeMonth(delta: Long) = changeFilters { it.copy(selectedMonth = it.selectedMonth.plusMonths(delta), page = 0) }
    fun changeShift(id: String?) = changeFilters { it.copy(selectedShiftId = id, page = 0) }
    fun changeSearch(query: String) = changeFilters { it.copy(searchQuery = query, page = 0) }

    private fun changeFilters(update: (TabStateStore.MonthlyFilterState) -> TabStateStore.MonthlyFilterState) {
        val owner = bindOwner()
        load(update(mutableState.value.filters), owner)
    }

    private fun load(filters: TabStateStore.MonthlyFilterState, expectedOwner: Pair<String, Long>?) {
        cancelPending()
        val generation = queryGeneration
        mutableState.value = MonthlyRosterUiState(filters = filters, shifts = mutableState.value.shifts)
        if (expectedOwner == null) {
            mutableState.value = mutableState.value.copy(failure = "انتهت الجلسة؛ يرجى تسجيل الدخول")
            return
        }
        persistFilters()
        val task = Runnable start@{
            if (generation != queryGeneration) return@start
            pendingLoad = null
            pendingQuery = submitRead(Runnable {
                val result = runCatching {
                    val user = requireActiveSession()
                    if (expectedOwner != (user.sessionOwnerId to user.authVersion)) throw DomainException("تغيرت الجلسة؛ أعد فتح الكشف")
                    val available = listShifts()
                    val rows = readRoster(filters.selectedMonth, filters.selectedShiftId, filters.searchQuery, filters.page, pageSize)
                    rows to available
                }
                postMain(Runnable delivery@{
                    if (generation != queryGeneration) return@delivery
                    val active = runCatching { requireActiveSession() }.getOrNull()
                    if (active == null || expectedOwner != (active.sessionOwnerId to active.authVersion) || sessionOwner() != expectedOwner) {
                        mutableState.value = MonthlyRosterUiState(filters = filters, failure = "تغيرت الجلسة؛ أعد تحميل الكشف")
                        return@delivery
                    }
                    result.onSuccess { (rows, available) ->
                        mutableState.value = MonthlyRosterUiState(filters.copy(page = rows.page), available, rows.rows, rows.totalCount, expectedOwner)
                        persistFilters()
                    }.onFailure { mutableState.value = mutableState.value.copy(failure = UserFacingErrors.message(it, "تعذر تحميل التمام الشهري")) }
                })
            })
        }
        pendingLoad = task
        postMainDelayed(task, 180)
    }

    fun changePage(delta: Int) {
        val data = mutableState.value
        if (!data.loaded || data.loadedOwner != sessionOwner()) return
        val page = (data.filters.page + delta).coerceIn(0, ((data.totalCount - 1).coerceAtLeast(0)) / pageSize)
        if (page != data.filters.page) load(data.filters.copy(page = page), data.loadedOwner)
    }

    fun canOpenProfile(employeeId: String): Boolean {
        val data = mutableState.value
        if (!data.loaded || data.rows.none { it.employeeId == employeeId }) return false
        val active = runCatching { requireActiveSession() }.getOrNull() ?: return false
        return data.loadedOwner == (active.sessionOwnerId to active.authVersion) && data.loadedOwner == sessionOwner()
    }

    fun exportSnapshot(): MonthlyExportSnapshot? {
        val data = mutableState.value
        if (!data.loaded) return null
        val user = requireActiveSession()
        if (data.loadedOwner != (user.sessionOwnerId to user.authVersion) || data.loadedOwner != sessionOwner()) throw DomainException("تغيرت جلسة المستخدم؛ أعد تحميل الكشف")
        val selectedMonth = data.filters.selectedMonth
        val shiftLabel = (data.shifts.firstOrNull { it.id == data.filters.selectedShiftId }?.name ?: "الكل") + " (حسب الشفت الفعلي لكل يوم)"
        return MonthlyExportSnapshot(selectedMonth, data.filters.selectedShiftId, data.filters.searchQuery, shiftLabel, user.sessionOwnerId, user.authVersion)
    }

    fun clearView() {
        persistFilters()
        cancelPending()
        boundOwner = null
        mutableState.value = MonthlyRosterUiState()
    }

    override fun onCleared() { clearView(); super.onCleared() }
}
