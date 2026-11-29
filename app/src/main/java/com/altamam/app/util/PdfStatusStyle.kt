package com.altamam.app.util

import com.altamam.app.model.AttendanceStatus
import kotlin.math.pow

/** Opaque print colors derived from the report's historical status snapshot, not a fixed palette. */
data class PdfStatusStyle(val background: Int, val foreground: Int) {
    companion object {
        private val rgb = Regex("^#[0-9A-Fa-f]{6}$")
        private val neutral = PdfStatusStyle(0xFFE5E7EB.toInt(), 0xFF111827.toInt())
        private val black = 0xFF000000.toInt()
        private val white = 0xFFFFFFFF.toInt()

        fun from(status: AttendanceStatus): PdfStatusStyle {
            val background = parse(status.colorHex) ?: return neutral
            val configured = parse(status.textColorHex)
            val foreground = if (configured != null && contrast(background, configured) >= 4.5) configured
            else if (contrast(background, black) >= contrast(background, white)) black else white
            return PdfStatusStyle(background, foreground)
        }

        private fun parse(value: String): Int? = if (rgb.matches(value))
            (0xFF000000L or value.substring(1).toLong(16)).toInt() else null

        fun contrast(first: Int, second: Int): Double {
            val a = luminance(first)
            val b = luminance(second)
            return (maxOf(a, b) + 0.05) / (minOf(a, b) + 0.05)
        }

        private fun luminance(color: Int): Double {
            fun linear(shift: Int): Double {
                val v = ((color ushr shift) and 255) / 255.0
                return if (v <= 0.04045) v / 12.92 else ((v + 0.055) / 1.055).pow(2.4)
            }
            return 0.2126 * linear(16) + 0.7152 * linear(8) + 0.0722 * linear(0)
        }
    }
}
