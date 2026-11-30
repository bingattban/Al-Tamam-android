package android.app.job
import android.content.ComponentName
import android.content.Context
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.Executor
class JobInfo(val id: Int, val service: ComponentName, val persisted: Boolean, val interval: Long, val flex: Long) {
    class Builder(private val id: Int, private val service: ComponentName) {
        private var persisted = false
        private var interval = 0L
        private var flex = 0L
        fun setPersisted(value: Boolean) = apply { persisted = value }
        fun setPeriodic(interval: Long, flex: Long) = apply { this.interval = interval; this.flex = flex }
        fun build() = JobInfo(id, service, persisted, interval, flex)
    }
}
class JobScheduler {
    companion object { const val RESULT_SUCCESS = 1; const val RESULT_FAILURE = 0 }
    var scheduleResult = RESULT_SUCCESS
    var calls = 0
    var pending: JobInfo? = null
    fun getPendingJob(id: Int) = pending?.takeIf { it.id == id }
    fun schedule(info: JobInfo): Int { calls++; if (scheduleResult == RESULT_SUCCESS) pending = info; return scheduleResult }
}
class JobParameters
open class JobService : Context() {
    val finished = CountDownLatch(1)
    private val callbacks = LinkedBlockingQueue<Runnable>()
    val mainExecutor = Executor { callbacks.add(it) }
    fun deliverCompletion(): Boolean {
        val callback = callbacks.poll(5, TimeUnit.SECONDS) ?: return false
        callback.run()
        return true
    }
    var finishCalls = 0
    @Volatile var retry: Boolean? = null
    open fun onStartJob(params: JobParameters): Boolean = false
    open fun onStopJob(params: JobParameters): Boolean = false
    open fun onDestroy() {}
    fun jobFinished(params: JobParameters, needsReschedule: Boolean) { finishCalls++; retry = needsReschedule; finished.countDown() }
    fun awaitFinish() = deliverCompletion() && finished.await(5, TimeUnit.SECONDS)
}
