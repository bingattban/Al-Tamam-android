package com.altamam.app.util

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.altamam.app.AlTamamApp

/**
 * Schedules a daily midnight (00:00) rollover check so attendance rolls over automatically
 * even when the app is closed (Section 8), while remaining 100% idempotent with launch backfill.
 */
object RolloverScheduler {

    private const val REQUEST_CODE = 8001
    const val ACTION_DAILY_ROLLOVER = "com.altamam.app.action.TRUSTED_DAILY_ROLLOVER"

    fun scheduleMidnightRollover(context: Context) {
        try {
            val am = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
            val intent = Intent(context, MidnightRolloverReceiver::class.java).apply {
                action = ACTION_DAILY_ROLLOVER
            }
            val pi = PendingIntent.getBroadcast(
                context,
                REQUEST_CODE,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            // The trigger is 00:00 in the approved Asia/Aden zone, regardless of phone settings.
            val nextTriggerMillis = DateUtils.nextDailyRolloverInstant().toEpochMilli()
            am.setInexactRepeating(
                AlarmManager.RTC_WAKEUP,
                nextTriggerMillis,
                AlarmManager.INTERVAL_DAY,
                pi
            )
        } catch (failure: Exception) {
            AppDiagnostics.failure(AppDiagnostics.Event.ROLLOVER_SCHEDULE_FAILED, failure)
            // Safe fallback: launch/resume backfill always covers missed days
        }
    }
}

class MidnightRolloverReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        when (intent?.action) {
            RolloverScheduler.ACTION_DAILY_ROLLOVER -> {
                // An internal, immutable PendingIntent delivers this to a non-exported receiver.
                // Unlike a screen/user request this maintenance operation is not a user action.
                // BroadcastReceiver.onReceive runs on the main thread: do not perform
                // long multi-day SQLite recovery here. The application queues an
                // idempotent background catch-up; next launch/resume retries if killed.
                AlTamamApp.instance.requestRolloverCatchUp()
                RolloverScheduler.scheduleMidnightRollover(context)
            }
            Intent.ACTION_BOOT_COMPLETED -> {
                // Application.onCreate already queues recovery on process startup.
                RolloverScheduler.scheduleMidnightRollover(context)
            }
            else -> Unit  // Never treat arbitrary broadcasts as trusted maintenance requests.
        }
    }
}
