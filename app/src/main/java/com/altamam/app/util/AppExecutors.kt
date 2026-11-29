package com.altamam.app.util

import android.os.Handler
import android.os.Looper
import java.util.concurrent.ExecutorService
import java.util.concurrent.Future
import java.util.concurrent.ThreadFactory
import java.util.concurrent.atomic.AtomicInteger

/**
 * Centralized background execution pools for Al-Tamam.
 * - [readExecutor]: 2-thread pool for concurrent SQLite WAL reads (Home, Roster, Analytics).
 * - [ioExecutor]: 2-thread pool for Excel/PDF/Backup file operations.
 * - [mainHandler]: shared main-looper handler for UI delivery.
 */
class AppExecutors {
    private val mainHandler = Handler(Looper.getMainLooper())

    private val readExecutor: ExecutorService = ReadTaskExecutor(2, namedFactory("altamam-read"))
    private val ioExecutor: ExecutorService = ReadTaskExecutor(2, namedFactory("altamam-io"))

    fun submitRead(task: Runnable): Future<*> = readExecutor.submit(task)

    fun submitIo(task: Runnable): Future<*> = ioExecutor.submit(task)

    fun postMain(action: Runnable) {
        if (Looper.myLooper() == Looper.getMainLooper()) action.run()
        else mainHandler.post(action)
    }

    fun postMainDelayed(action: Runnable, delayMs: Long) {
        mainHandler.postDelayed(action, delayMs)
    }

    fun removeMainCallbacks(action: Runnable) {
        mainHandler.removeCallbacks(action)
    }

    private fun namedFactory(prefix: String): ThreadFactory {
        val counter = AtomicInteger(1)
        return ThreadFactory { runnable ->
            Thread(runnable, "$prefix-${counter.getAndIncrement()}").apply {
                isDaemon = true
            }
        }
    }
}
