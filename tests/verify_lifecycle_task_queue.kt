import com.altamam.app.util.LifecycleTaskQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.atomic.AtomicBoolean

private fun await(latch: CountDownLatch) = check(latch.await(5, TimeUnit.SECONDS)) { "Timed out" }
fun main() {
    val executor = Executors.newSingleThreadExecutor()
    val queue = LifecycleTaskQueue(executor)
    val started = CountDownLatch(1)
    val release = CountDownLatch(1)
    val finished = CountDownLatch(1)
    val interrupted = AtomicBoolean(false)
    val queuedRan = AtomicBoolean(false)
    check(queue.submit {
        started.countDown()
        try { await(release) } catch (_: InterruptedException) { interrupted.set(true) }
        finally { finished.countDown() }
    })
    try {
        await(started)
        repeat(500) { check(queue.submit { queuedRan.set(true) }) }
        check(queue.pendingCount == 500)
        queue.close()
        check(queue.pendingCount == 0)
        queue.close()
        check(!queue.submit { error("closed queue accepted work") })
        check(!executor.isTerminated) { "running work was interrupted" }
    } finally { release.countDown(); queue.close() }
    await(finished)
    check(executor.awaitTermination(5, TimeUnit.SECONDS))
    check(!interrupted.get())
    check(!queuedRan.get())
    println("PASS: admitted task completes; 500 waiting closures released immediately; close idempotent; new submission rejected")

    val secondExecutor = Executors.newSingleThreadExecutor()
    val second = LifecycleTaskQueue(secondExecutor)
    val first = CountDownLatch(1)
    val next = CountDownLatch(1)
    try {
        check(second.submit { first.countDown() })
        check(second.submit { check(first.count == 0L); next.countDown() })
        await(next)
    } finally { second.close() }
    check(secondExecutor.awaitTermination(5, TimeUnit.SECONDS))
    println("PASS: normal tasks execute in order")

    // A blocked admitted read plus 1000 replacements must retain only the newest
    // pending request per key, without dropping ordinary writes or other read keys.
    val pool = ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS, LinkedBlockingQueue<Runnable>())
    val latest = LifecycleTaskQueue(pool)
    val entered = CountDownLatch(1)
    val unblock = CountDownLatch(1)
    val completed = CountDownLatch(3)
    val effects = mutableListOf<String>()
    check(latest.submitLatest("search") { entered.countDown(); await(unblock); effects.add("admitted") })
    try {
        await(entered)
        repeat(1000) { n -> check(latest.submitLatest("search") { effects.add("search-$n"); completed.countDown() }) }
        check(latest.submit { effects.add("write"); completed.countDown() })
        check(latest.submitLatest("calendar") { effects.add("calendar-old") })
        check(latest.submitLatest("calendar") { effects.add("calendar-new"); completed.countDown() })
        check(latest.pendingCount == 3)
        check(pool.queue.size == 3) { "Superseded executor entries retained" }
        unblock.countDown()
        await(completed)
    } finally { unblock.countDown(); latest.close() }
    check(pool.awaitTermination(5, TimeUnit.SECONDS))
    check(effects == listOf("admitted", "search-999", "write", "calendar-new")) { effects }
    println("PASS: 1000 replacements, 3 pending entries, FIFO writes and independent keys preserved")

    val closingPool = ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS, LinkedBlockingQueue<Runnable>())
    val closing = LifecycleTaskQueue(closingPool)
    val closingEntered = CountDownLatch(1)
    val closingRelease = CountDownLatch(1)
    val obsoleteRan = AtomicBoolean(false)
    check(closing.submit { closingEntered.countDown(); await(closingRelease) })
    try {
        await(closingEntered)
        repeat(1000) { check(closing.submitLatest("search") { obsoleteRan.set(true) }) }
        check(closing.submit { obsoleteRan.set(true) })
        closing.close()
        check(closing.pendingCount == 0 && closingPool.queue.isEmpty())
        check(!closing.submitLatest("search") { obsoleteRan.set(true) })
    } finally { closingRelease.countDown(); closing.close() }
    check(closingPool.awaitTermination(5, TimeUnit.SECONDS))
    check(!obsoleteRan.get())
    println("PASS: close removes pending entries without interrupting admitted work")

    // Closing a sub-view must drop only its waiting page work. Other requests and writes survive.
    val cancelPool = ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS, LinkedBlockingQueue<Runnable>())
    val cancel = LifecycleTaskQueue(cancelPool)
    val cancelEntered = CountDownLatch(1)
    val cancelRelease = CountDownLatch(1)
    val cancelledRan = AtomicBoolean(false)
    val preserved = mutableListOf<String>()
    check(cancel.submitLatest("pdf-page") { cancelEntered.countDown(); await(cancelRelease); preserved.add("admitted") })
    try {
        await(cancelEntered)
        repeat(1000) { check(cancel.submitLatest("pdf-page") { cancelledRan.set(true) }) }
        check(cancel.submitLatest("other") { preserved.add("other") })
        check(cancel.submit { preserved.add("write") })
        cancel.cancelLatest("pdf-page")
        cancel.cancelLatest("pdf-page")
        check(cancel.pendingCount == 2 && cancelPool.queue.size == 2)
        check(cancel.submitLatest("pdf-page") { preserved.add("new-preview") })
        val done = CountDownLatch(1)
        check(cancel.submit { done.countDown() })
        cancelRelease.countDown()
        await(done)
    } finally { cancelRelease.countDown(); cancel.close() }
    check(cancelPool.awaitTermination(5, TimeUnit.SECONDS))
    check(!cancelledRan.get())
    check(preserved == listOf("admitted", "other", "write", "new-preview")) { preserved }
    println("PASS: keyed cancellation removes obsolete preview, preserves admitted work, writes, other keys and replacement")

}
