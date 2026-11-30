package com.google.android.material.dialog
import android.content.Context
import android.view.View
import androidx.appcompat.app.AlertDialog
class MaterialAlertDialogBuilder(context: Context) {
    fun setTitle(title: String) = this
    fun setMessage(message: String) = this
    fun setView(view: View) = this
    fun setPositiveButton(label: String, handler: ((Any?, Int)->Unit)?) = this
    fun setNegativeButton(label: String, handler: ((Any?, Int)->Unit)?) = this
    fun create(): AlertDialog = AlertDialog()
    fun show(): AlertDialog = AlertDialog()
}
