package com.altamam.app.util

import java.util.concurrent.Callable
import java.util.concurrent.FutureTask
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.RunnableFuture
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** Remove cancelled tasks immediately, rather than retaining queue entries until a worker is free. */
internal class ReadTaskExecutor(threads: Int, factory: ThreadFactory) : ThreadPoolExecutor(
    threads, threads, 0L, TimeUnit.MILLISECONDS, LinkedBlockingQueue<Runnable>(), factory
) {
    override fun <T> newTaskFor(runnable: Runnable, value: T): RunnableFuture<T> =
        newTaskFor(Callable { runnable.run(); value })

    override fun <T> newTaskFor(callable: Callable<T>): RunnableFuture<T> =
        object : FutureTask<T>(callable) {
            override fun done() {
                if (isCancelled) this@ReadTaskExecutor.remove(this)
            }
        }
}
