package com.altamam.app.util

/** Packs consecutive complete employee blocks, never shrinking merely to fill a remainder. */
internal object PdfEmployeePagination {
    const val MIN_SCALE = 0.75f
    data class Placement(val newPage: Boolean, val scale: Float, val height: Float)

    fun place(height: Float, available: Float, capacity: Float): Placement? {
        require(height.isFinite() && height > 0f && capacity.isFinite() && capacity > 0f)
        require(available.isFinite() && available in 0f..capacity)
        val scale = if (height <= capacity) 1f else capacity / height
        if (scale < MIN_SCALE) return null
        val renderedHeight = (height * scale).coerceAtMost(capacity)
        return Placement(renderedHeight > available, scale, renderedHeight)
    }
}
