package com.altamam.app.util
import android.content.Context
import android.view.View
object UiHelper {
    fun showNotice(context: Context, text: String, playSound:Boolean=false) {}
    fun createCard(ctx: Context, padding: Int): android.widget.LinearLayout = android.widget.LinearLayout(ctx)
    fun showDatePicker(context: Context, initialIso: String, onSelected: (String) -> Unit) {}
    fun createTableCell(ctx: Context, text: String, width: Int, isHeader: Boolean = false, alignCenter: Boolean = true): android.widget.TextView = android.widget.TextView(ctx)
    fun dp(ctx: Context, size: Int): Int = size
}
object FontHelper { fun applyFontTree(context: Context, view: View) {} }
