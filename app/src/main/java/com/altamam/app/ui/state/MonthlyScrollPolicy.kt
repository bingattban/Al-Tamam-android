package com.altamam.app.ui.state

/** RTL-relative position of the day cell immediately after the pinned name. */
internal object MonthlyScrollPolicy {
    fun todayOffset(day: Int, prefixPx: Int, shiftPx: Int, dayWidthPx: Int): Int {
        if (day !in 1..31) return 0
        return prefixPx + shiftPx + (day - 1) * dayWidthPx
    }
}
