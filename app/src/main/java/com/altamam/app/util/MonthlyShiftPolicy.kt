package com.altamam.app.util

import java.time.LocalDate
import java.time.YearMonth
import com.altamam.app.model.MembershipPeriod

/** One immutable shift identity/label from the employee history, ordered by effective date. */
data class EffectiveShiftVersion(val effectiveDate: String, val shiftId: String, val shiftName: String)

data class MonthlyShiftProjection(
    /** Days in the force AND assigned to the selected shift (or any shift when no filter). */
    val includedDays: Set<Int>,
    /** Eligible days assigned to another shift, not absent and not missing attendance. */
    val outsideSelectedShiftDays: Set<Int>,
    /** Historical shift names in order of actual appearance during the month. */
    val displayShiftName: String
)

/**
 * Daily shift filtering uses the immutable employee-history snapshots, NOT today's master shift.
 * A transferred employee appears in each relevant shift's month filter, but only their days
 * in that shift are shown. Days in other shifts are masked, including in Excel exports.
 */
object MonthlyShiftPolicy {
    fun project(
        month: YearMonth,
        joinedDate: String,
        removedDate: String?,
        orderedHistory: List<EffectiveShiftVersion>,
        selectedShiftId: String?,
        membershipPeriods: List<MembershipPeriod> = listOf(MembershipPeriod(joinedDate, removedDate))
    ): MonthlyShiftProjection {
        val history = orderedHistory.sortedBy { it.effectiveDate }
        val included = linkedSetOf<Int>()
        val otherShift = linkedSetOf<Int>()
        val labels = mutableListOf<String>()
        var historicalIndex = 0
        var current: EffectiveShiftVersion? = null
        for (number in 1..month.lengthOfMonth()) {
            val date = month.atDay(number)
            // History versions are inclusive from their effective calendar date.
            while (historicalIndex < history.size &&
                LocalDate.parse(history[historicalIndex].effectiveDate) <= date) {
                current = history[historicalIndex++]
            }
            if (membershipPeriods.none { it.contains(date.toString()) }) continue
            val historicalShift = current
            // Missing history must NEVER be guessed from today's shift membership.
            if (historicalShift == null) {
                if (selectedShiftId == null) included.add(number)
                if (labels.lastOrNull() != "شفت غير موثق تاريخيا") labels.add("شفت غير موثق تاريخيا")
                continue
            }
            if (selectedShiftId == null || historicalShift.shiftId == selectedShiftId) {
                included.add(number)
                if (labels.lastOrNull() != historicalShift.shiftName) labels.add(historicalShift.shiftName)
            } else {
                otherShift.add(number)
            }
        }
        return MonthlyShiftProjection(included, otherShift, labels.joinToString(" ← ").ifEmpty { "-" })
    }
}
