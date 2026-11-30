package com.altamam.app.util

/** Fixed diagnostic events; never accept credentials, records, file paths or exception messages. */
internal object AppDiagnostics {
    enum class Event {
        APP_START, APP_READY, APP_START_FAILED,
        LOGIN_REQUEST, LOGIN_SUCCESS, LOGIN_FAILED, AUTH_CHECK_FAILED, AUTH_QUEUE_FAILED,
        MAINTENANCE_START, ROLLOVER_COMPLETE, BACKUP_CHECK_COMPLETE, MAINTENANCE_FAILED,
        MAINTENANCE_QUEUE_FAILED, CACHE_CLEANUP_FAILED,
        ROLLOVER_SCHEDULE_FAILED, DAILY_JOB_SCHEDULE_FAILED, DAILY_JOB_QUEUE_FAILED
    }

    enum class Operation {
        IMPORT_PREVIEW, IMPORT_COMMIT, REPORT_GENERATION,
        PDF_EXPORT, PDF_PREVIEW, PDF_PAGE, MONTHLY_EXCEL_EXPORT
    }

    /** Observe the worker itself, independently of whether its UI callback survives. */
    fun <T> track(operation: Operation, task: () -> T): T {
        emitName("${operation.name}_START", null)
        val result = try {
            task()
        } catch (failure: Throwable) {
            emitName("${operation.name}_FAILED", failure)
            throw failure
        }
        emitName("${operation.name}_COMPLETE", null)
        return result
    }

    const val TAG = "AlTamam"
    // No sink in production. Volatile publication supports background workers.
    @Volatile private var sink: ((Boolean, String) -> Unit)? = null

    fun configure(debuggable: Boolean, writer: (Boolean, String) -> Unit) {
        sink = if (debuggable) writer else null
    }

    fun event(event: Event) = emit(event, null)

    fun failure(event: Event, failure: Throwable) = emit(event, failure)

    private fun emit(event: Event, failure: Throwable?) = emitName(event.name, failure)

    private fun emitName(name: String, failure: Throwable?) {
        val writer = sink ?: return
        try {
            // Type only: never print Throwable.toString(), messages, causes or stack traces.
            val message = if (failure == null) name
                else "$name type=${failure.javaClass.name}"
            writer(failure != null, message)
        } catch (_: RuntimeException) {
            // Diagnostics must never change the outcome of application operations.
        }
    }
}
