package com.google.android.material.appbar
import android.content.Context
import android.widget.TextView
class MaterialToolbar(ctx: Context): TextView(ctx) {
    var title: String = ""
    fun setTitleTextColor(color: Int) {}
    fun setNavigationIcon(id: Int) {}
    fun setNavigationOnClickListener(callback: () -> Unit) {}
}
