package com.altamam.app.util

import java.util.concurrent.ExecutorService
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** Serial queue per authorized Activity. Replacing a read never interrupts admitted work. */
internal class LifecycleTaskQueue(private val worker: ExecutorService = ThreadPoolExecutor(
    1, 1, 0L, TimeUnit.MILLISECONDS, LinkedBlockingQueue<Runnable>()
)) {
    private val lock = Any()
    private var closed = false
    private val waiting = mutableSetOf<Pending>()
    internal val pendingCount: Int get() = synchronized(lock) { waiting.size }

    private inner class Pending(val key: String?, var action: (() -> Unit)?) : Runnable {
        override fun run() {
            val admitted = synchronized(lock) {
                waiting.remove(this)
                action.also { action = null }
            }
            admitted?.invoke()
        }
    }

    fun submit(task: () -> Unit): Boolean = enqueue(null, task)

    /** Only for supersedable reads whose results are already guarded by request identity. */
    fun submitLatest(key: String, task: () -> Unit): Boolean = enqueue(key, task)

    /** Discard waiting work for a closed sub-view, without touching admitted work or other keys. */
    fun cancelLatest(key: String) = synchronized(lock) {
        waiting.filter { it.key == key }.forEach { waiting.remove(it); discard(it) }
    }

    private fun discard(entry: Pending) {
        // The executor may have dequeued the entry already. Clearing the action under
        // the same lock still prevents admission if it has not begun.
        entry.action = null
        (worker as? ThreadPoolExecutor)?.remove(entry)
    }

    private fun enqueue(key: String?, task: () -> Unit): Boolean = synchronized(lock) {
        if (closed) return@synchronized false
        val superseded = if (key == null) emptyList() else waiting.filter { it.key == key }
        val entry = Pending(key, task)
        waiting.add(entry)
        try {
            worker.execute(entry)
        } catch (e: RuntimeException) {
            waiting.remove(entry)
            entry.action = null
            throw e
        }
        // Accept first; a rejected replacement must not discard the previous request.
        superseded.forEach { waiting.remove(it); discard(it) }
        true
    }

    fun close() = synchronized(lock) {
        if (!closed) {
            closed = true
            waiting.forEach { discard(it) }
            waiting.clear()
            worker.shutdown()
        }
    }
}

/**
 * One-shot delivery tickets for supersedable, value-only UI reads. A worker may
 * finish after replacement or cancellation; its queued UI callback must not
 * deliver. Keep at most one ticket per active key and never interrupt work.
 */
internal class LatestResultGate {
    internal class Ticket internal constructor(internal val key: String)
    private val lock = Any()
    private val current = mutableMapOf<String, Ticket>()
    private var closed = false
    internal val pendingCount: Int get() = synchronized(lock) { current.size }

    fun issue(key: String): Ticket? = synchronized(lock) {
        if (closed) null else Ticket(key).also { current[key] = it }
    }

    /** Called on the UI thread immediately before delivery; also releases the ticket. */
    fun take(ticket: Ticket): Boolean = synchronized(lock) {
        if (closed || current[ticket.key] !== ticket) false
        else { current.remove(ticket.key); true }
    }

    fun cancel(key: String) = synchronized(lock) { current.remove(key); Unit }

    fun close() = synchronized(lock) {
        closed = true
        current.clear()
    }
}
