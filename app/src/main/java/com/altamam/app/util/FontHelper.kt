package com.altamam.app.util

import android.content.Context
import android.graphics.Typeface
import com.altamam.app.R

/** Fixed bundled typography: Tajawal for body, Cairo Bold for headings in PDF and UI. */
object FontHelper {
    const val FONT_PAIRED = "PAIRED"
    fun getReportTypefaces(context: Context): Pair<Typeface, Typeface> =
        context.resources.getFont(R.font.tajawal_regular) to context.resources.getFont(R.font.cairo_bold)
}
