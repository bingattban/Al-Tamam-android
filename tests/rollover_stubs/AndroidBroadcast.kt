package android.content

import android.app.AlarmManager
open class Context {
    val alarm = AlarmManager()
    open fun getSystemService(name: String): Any? = if(name == ALARM_SERVICE) alarm else null
    companion object { const val ALARM_SERVICE = "alarm" }
}
open class BroadcastReceiver { open fun onReceive(context: Context, intent: Intent?) {} }
class Intent(val context: Context, val target: Class<*>) {
    var action: String? = null
    companion object { const val ACTION_BOOT_COMPLETED = "android.intent.action.BOOT_COMPLETED" }
}
