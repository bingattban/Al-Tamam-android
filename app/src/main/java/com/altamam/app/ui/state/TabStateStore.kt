package com.altamam.app.ui.state

import com.altamam.app.util.DateUtils
import java.time.YearMonth

/** Session-scoped filter preferences only. Attendance is never cached between tabs. */
class TabStateStore {
    data class MonthlyFilterState(
        val selectedMonth: YearMonth = YearMonth.from(DateUtils.today()),
        val selectedShiftId: String? = null,
        val searchQuery: String = "",
        val page: Int = 0
    )

    private var boundOwner: Pair<String, Long>? = null
    private var monthlyState = MonthlyFilterState()

    @Synchronized
    fun getMonthlyFilters(owner: Pair<String, Long>): MonthlyFilterState {
        if (boundOwner != owner) {
            boundOwner = owner
            monthlyState = MonthlyFilterState()
        }
        return monthlyState
    }

    @Synchronized
    fun saveMonthlyFilters(owner: Pair<String, Long>, state: MonthlyFilterState) {
        // Late results from a previous owner cannot overwrite the new owner's filters.
        if (boundOwner == owner) monthlyState = state
    }

    @Synchronized
    fun clear() {
        boundOwner = null
        monthlyState = MonthlyFilterState()
    }
}
