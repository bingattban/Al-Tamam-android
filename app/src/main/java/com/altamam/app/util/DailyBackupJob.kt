package com.altamam.app.util

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import com.altamam.app.AlTamamApp
import java.util.concurrent.Future
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadFactory

/** Framework-managed fallback for the midnight alarm. No additional Maven dependency. */
object DailyBackupJob {
    private const val JOB_ID = 8102
    private const val DAY_MS = 24L * 60 * 60 * 1000
    fun ensureScheduled(context: Context) {
        try {
            val scheduler = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler ?: return
            if (scheduler.getPendingJob(JOB_ID) != null) return // do not reset the period on each launch
            val info = JobInfo.Builder(JOB_ID, ComponentName(context, DailyBackupJobService::class.java))
                .setPersisted(true)
                .setPeriodic(DAY_MS, 4L * 60 * 60 * 1000)
                .build()
            if (scheduler.schedule(info) != JobScheduler.RESULT_SUCCESS) {
                AppDiagnostics.failure(AppDiagnostics.Event.DAILY_JOB_SCHEDULE_FAILED, IllegalStateException())
            }
        } catch (failure: Exception) {
            AppDiagnostics.failure(AppDiagnostics.Event.DAILY_JOB_SCHEDULE_FAILED, failure)
            // The existing alarm and foreground recovery remain available.
        }
    }
}

/** Android holds the job active while the worker runs. All database work is off the main thread. */
class DailyBackupJobService : JobService() {
    // JobService callbacks and completion run on the main thread. A unique run token
    // prevents a stopped worker's late result from finishing a replacement job.
    private var active: Any? = null
    private var pending: Future<*>? = null

    companion object {
        // Process-owned: even a replacement service cannot create a backlog of threads
        // waiting for maintenanceLock. Stopped queued jobs are removed immediately.
        private val worker = ReadTaskExecutor(1, ThreadFactory { action ->
            Thread(action, "altamam-daily-job").apply { isDaemon = true }
        })
    }
    override fun onStartJob(params: JobParameters): Boolean {
        if (active != null) return false
        val token = Any()
        active = token
        try {
            pending = worker.submit {
                val failed = runCatching { AlTamamApp.instance.runDailyMaintenance() }.isFailure
                mainExecutor.execute {
                    if (active === token) {
                        active = null
                        pending = null
                        jobFinished(params, failed)
                    }
                }
            }
        } catch (failure: RejectedExecutionException) {
            AppDiagnostics.failure(AppDiagnostics.Event.DAILY_JOB_QUEUE_FAILED, failure)
            active = null
            pending = null
            // The persisted periodic job, alarm and foreground catch-up remain available.
            return false
        }
        return true
    }
    override fun onStopJob(params: JobParameters): Boolean {
        // This service is dedicated to one job ID. Stop parameters can be a different
        // framework object from the one delivered by onStartJob.
        stopPending()
        // Any in-flight transaction finishes atomically; the next retry cannot duplicate a snapshot.
        return true
    }

    override fun onDestroy() {
        stopPending()
        super.onDestroy()
    }

    private fun stopPending() {
        active = null
        // Do not interrupt database work already admitted to the executor.
        pending?.cancel(false)
        pending = null
    }
}
