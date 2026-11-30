package com.altamam.app.ui.state

/** ID-based selection, independent of display order or search query. */
internal object DailySelectionPolicy {
    fun visibleCount(selected: Set<String>, visible: Set<String>): Int = selected.count { it in visible }
    fun toggleVisible(selected: Set<String>, visible: Set<String>): Set<String> =
        if (visible.isEmpty()) selected else if (visible.all { it in selected }) selected - visible else selected + visible
    fun keepVisible(selected: Set<String>, visible: Set<String>): Set<String> = selected intersect visible
}
