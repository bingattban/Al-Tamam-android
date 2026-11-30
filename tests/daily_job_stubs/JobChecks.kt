import android.app.job.JobParameters
import android.content.Context
import com.altamam.app.AlTamamApp
import com.altamam.app.util.DailyBackupJob
import com.altamam.app.util.AppDiagnostics
import android.app.job.JobScheduler
import com.altamam.app.util.DailyBackupJobService
fun main() {
    val events = mutableListOf<String>()
    AppDiagnostics.configure(true) { failed, message -> if (failed) events.add(message) }
    val rejected = Context()
    rejected.scheduler.scheduleResult = JobScheduler.RESULT_FAILURE
    DailyBackupJob.ensureScheduled(rejected)
    check(rejected.scheduler.pending == null && events.single().startsWith("DAILY_JOB_SCHEDULE_FAILED type="))
    rejected.scheduler.scheduleResult = JobScheduler.RESULT_SUCCESS
    DailyBackupJob.ensureScheduled(rejected)
    check(rejected.scheduler.pending != null && rejected.scheduler.calls == 2)
    val throwing = object : Context() {
        override fun getSystemService(name: String): Any? = throw SecurityException("PRIVATE SCHEDULE DATA")
    }
    DailyBackupJob.ensureScheduled(throwing)
    check(events.size == 2 && events.last().endsWith("java.lang.SecurityException") && events.none { "PRIVATE" in it })
    AppDiagnostics.configure(false) { _, _ -> error("release must not log") }
    DailyBackupJob.ensureScheduled(throwing)
    println("PASS: schedule rejection, retry, exception redaction and release logging disabled")
    val context = Context()
    DailyBackupJob.ensureScheduled(context)
    DailyBackupJob.ensureScheduled(context)
    check(context.scheduler.calls == 1)
    val info = checkNotNull(context.scheduler.pending)
    check(info.persisted && info.interval == 86_400_000L && info.flex == 14_400_000L)
    check(info.service.cls == DailyBackupJobService::class.java)
    val service = DailyBackupJobService()
    check(service.onStartJob(JobParameters()))
    check(service.awaitFinish() && service.retry == false && AlTamamApp.instance.calls == 1)
    AlTamamApp.instance.fail = true
    val retry = DailyBackupJobService()
    check(retry.onStartJob(JobParameters()))
    check(retry.awaitFinish() && retry.retry == true && AlTamamApp.instance.calls == 2)
    AlTamamApp.instance.fail = false
    val app = AlTamamApp.instance
    val entered = java.util.concurrent.CountDownLatch(1)
    val release = java.util.concurrent.CountDownLatch(1)
    app.entered = entered
    app.release = release
    val stopped = DailyBackupJobService()
    try {
        check(stopped.onStartJob(JobParameters()))
        check(entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
        check(!stopped.onStartJob(JobParameters())) // duplicate start
        check(stopped.onStopJob(JobParameters())) // different framework parameter object
        // Repeatedly stop queued replacements while the original transaction is running.
        // They must neither run nor interrupt the original, even across service instances.
        repeat(1000) { index ->
            val queued = DailyBackupJobService()
            check(queued.onStartJob(JobParameters()))
            if (index % 2 == 0) check(queued.onStopJob(JobParameters())) else queued.onDestroy()
        }
        check(app.calls == 3 && !app.interrupted)
        val replacement = DailyBackupJobService()
        check(replacement.onStartJob(JobParameters()))
        release.countDown()
        check(stopped.deliverCompletion() && stopped.finishCalls == 0)
        check(replacement.awaitFinish() && replacement.retry == false && replacement.finishCalls == 1)
        check(app.calls == 4 && !app.interrupted)
        println("PASS: 1000 stopped/destroyed queued jobs skipped; running job not interrupted")
        // A stopped completion must not finish a replacement on the same service.
        val secondEntered = java.util.concurrent.CountDownLatch(1)
        val secondRelease = java.util.concurrent.CountDownLatch(1)
        app.entered = secondEntered
        app.release = secondRelease
        try {
            check(replacement.onStartJob(JobParameters()))
            check(secondEntered.await(5, java.util.concurrent.TimeUnit.SECONDS))
            check(replacement.onStopJob(JobParameters()))
            check(replacement.onStartJob(JobParameters()))
            secondRelease.countDown()
            check(replacement.deliverCompletion() && replacement.finishCalls == 1)
            check(replacement.deliverCompletion() && replacement.finishCalls == 2)
            check(app.calls == 6 && !app.interrupted)
        } finally { secondRelease.countDown() }
    } finally {
        release.countDown()
        app.entered = null
        app.release = null
    }
    println("PASS: daily scheduling, retry, duplicate start, stop, destroy and replacement (typed host stubs)")
}
