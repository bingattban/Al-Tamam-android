package android.app

import android.content.Context
import android.content.Intent

class AlarmManager {
    var lastIntent: PendingIntent? = null
    var calls: Int = 0
    var lastStart: Long = 0
    fun setInexactRepeating(type: Int, triggerAtMillis: Long, intervalMillis: Long, operation: PendingIntent) {
        check(type == RTC_WAKEUP && intervalMillis == INTERVAL_DAY)
        lastIntent = operation
        lastStart = triggerAtMillis
        calls++
    }
    companion object { const val RTC_WAKEUP = 0; const val INTERVAL_DAY = 86_400_000L }
}

class PendingIntent private constructor(val intent: Intent, val flags: Int) {
    companion object {
        const val FLAG_UPDATE_CURRENT = 1
        const val FLAG_IMMUTABLE = 2
        fun getBroadcast(context: Context, requestCode: Int, intent: Intent, flags: Int): PendingIntent {
            check(requestCode == 8001)
            check(flags and FLAG_IMMUTABLE != 0)
            return PendingIntent(intent, flags)
        }
    }
}
