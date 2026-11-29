package test

import android.content.Context
import android.content.Intent
import com.altamam.app.AlTamamApp
import com.altamam.app.util.MidnightRolloverReceiver
import com.altamam.app.util.RolloverScheduler
import com.altamam.app.util.AppDiagnostics

fun main() {
    var tested = 0
    fun checkCase(description: String, condition: Boolean) {
        check(condition) { description }
        tested++
        println("PASS: $description")
    }
    val context = Context()
    val receiver = MidnightRolloverReceiver()
    val repo = AlTamamApp.instance.repository
    RolloverScheduler.scheduleMidnightRollover(context)
    checkCase("schedule registers one alarm", context.alarm.calls == 1)
    checkCase("alarm is bound to the private trusted action", context.alarm.lastIntent?.intent?.action == RolloverScheduler.ACTION_DAILY_ROLLOVER)
    checkCase("the scheduled time is in the future", context.alarm.lastStart > System.currentTimeMillis())
    receiver.onReceive(context, null)
    checkCase("null broadcast does not execute rollover", repo.trustedCalls == 0)
    receiver.onReceive(context, Intent(context, MidnightRolloverReceiver::class.java).apply { action = "arbitrary" })
    checkCase("arbitrary broadcast does not execute rollover", repo.trustedCalls == 0)
    receiver.onReceive(context, Intent(context, MidnightRolloverReceiver::class.java).apply { action = Intent.ACTION_BOOT_COMPLETED })
    checkCase("boot reschedules but does not change attendance", repo.trustedCalls == 0 && context.alarm.calls == 2)
    receiver.onReceive(context, Intent(context, MidnightRolloverReceiver::class.java).apply { action = RolloverScheduler.ACTION_DAILY_ROLLOVER })
    checkCase("trusted alarm triggers one rollover", repo.trustedCalls == 1)
    checkCase("trusted alarm schedules next check", context.alarm.calls == 3)
    val events = mutableListOf<String>()
    AppDiagnostics.configure(true) { failed, message -> if (failed) events.add(message) }
    val unavailable = object : Context() {
        override fun getSystemService(name: String): Any? = throw SecurityException("PRIVATE ALARM DATA")
    }
    RolloverScheduler.scheduleMidnightRollover(unavailable)
    checkCase("alarm failure is diagnosed without private data", events == listOf("ROLLOVER_SCHEDULE_FAILED type=java.lang.SecurityException"))
    AppDiagnostics.configure(false) { _, _ -> error("release must not log") }
    RolloverScheduler.scheduleMidnightRollover(unavailable)
    checkCase("release logging stays disabled", events.size == 1)
    println("$tested / $tested passing runtime checks")
}
