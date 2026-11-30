package com.altamam.app.util

import android.app.Activity
import android.content.Context
import android.graphics.Color
import android.media.RingtoneManager
import android.net.Uri
import android.widget.Toast
import com.altamam.app.AlTamamApp
import com.altamam.app.ui.EmployeeProfileDialog
import com.altamam.app.ui.BaseAuthActivity
import com.google.android.material.snackbar.Snackbar

object UiHelper {

    fun parseColorSafe(hex: String, fallback: Int = Color.parseColor("#0F2D4A")): Int = try {
        Color.parseColor(hex)
    } catch (_: Exception) {
        fallback
    }

    fun showNotice(context: Context, message: String, playSound: Boolean = false) {
        val settings = AlTamamApp.instance.sessionManager.getSettings()
        val foregroundActivity = context as? Activity
        if (foregroundActivity != null && !foregroundActivity.isFinishing) {
            // A snackbar honors exact millisecond durations; Android Toast supports only two fixed lengths.
            val dark = when (settings.themeMode) {
                "DARK" -> true
                "LIGHT" -> false
                else -> (context.resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) == android.content.res.Configuration.UI_MODE_NIGHT_YES
            }
            Snackbar.make(foregroundActivity.window.decorView, message,
                settings.notificationDurationSeconds.coerceIn(2, 15) * 1000)
                .setBackgroundTint(Color.parseColor(if (dark) "#DCE9F8" else "#102033"))
                .setTextColor(Color.parseColor(if (dark) "#102033" else "#F1F5F9"))
                .show()
        } else {
            Toast.makeText(context, message, Toast.LENGTH_LONG).show()
        }
        if (playSound) playNotificationSound(context)
    }

    fun playNotificationSound(context: Context) {
        val settings = AlTamamApp.instance.sessionManager.getSettings()
        if (settings.notificationSoundEnabled) {
            try {
                val uri = if (settings.notificationToneUri.isNotBlank()) {
                    Uri.parse(settings.notificationToneUri)
                } else {
                    RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
                }
                RingtoneManager.getRingtone(context, uri)?.play()
            } catch (_: Exception) {
            }
        }
    }

    /**
     * Read-only Employee Full Profile Dialog with Period-Filterable Report (Section 11).
     */
    fun showEmployeeProfileDialog(context: Context, employeeId: String) {
        val activity = context as? BaseAuthActivity ?: run {
            showNotice(context, "تعذر التحقق من جلسة عرض الملف الشخصي")
            return
        }
        if (activity.isFinishing || activity.isDestroyed) return
        val manager = activity.supportFragmentManager
        if (!manager.isStateSaved && manager.findFragmentByTag(EmployeeProfileDialog.TAG) == null) {
            EmployeeProfileDialog.newInstance(employeeId).showNow(manager, EmployeeProfileDialog.TAG)
        }
    }
}
