package android.content
import android.app.job.JobScheduler
open class Context {
    val scheduler = JobScheduler()
    open fun getSystemService(name: String): Any? = if (name == JOB_SCHEDULER_SERVICE) scheduler else null
    companion object { const val JOB_SCHEDULER_SERVICE = "jobscheduler" }
}
class ComponentName(val context: Context, val cls: Class<*>)
