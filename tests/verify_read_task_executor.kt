import com.altamam.app.util.ReadTaskExecutor
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ThreadFactory
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicBoolean

fun main() {
    val pool = ReadTaskExecutor(2, ThreadFactory { Thread(it) })
    val started = CountDownLatch(2)
    val release = CountDownLatch(1)
    val ran = AtomicInteger()
    val interrupted = AtomicBoolean(false)
    try {
        val running = List(2) { pool.submit(Runnable {
            started.countDown()
            try { check(release.await(10, TimeUnit.SECONDS)); ran.incrementAndGet() }
            catch (_: InterruptedException) { interrupted.set(true) }
        }) }
        check(started.await(5, TimeUnit.SECONDS))
        val waiting = List(1000) { pool.submit(Runnable { error("cancelled task executed") }) }
        val callable = pool.submit(Callable<Int> { error("cancelled callable executed") })
        check(pool.queue.size == 1001)
        waiting.forEach { check(it.cancel(false)) }
        check(callable.cancel(false))
        check(pool.queue.isEmpty())
        check(waiting.all { it.isCancelled && it.isDone })
        println("PASS 1000 cancelled queued reads removed immediately")
        check(running[0].cancel(false))
        val next = pool.submit(Runnable { ran.incrementAndGet() })
        check(pool.queue.size == 1)
        release.countDown()
        next.get(5, TimeUnit.SECONDS)
        running[1].get(5, TimeUnit.SECONDS)
        pool.shutdown()
        check(pool.awaitTermination(5, TimeUnit.SECONDS))
        check(!interrupted.get() && ran.get() == 3)
        println("PASS cancellation does not interrupt running reads; subsequent work completes")
    } finally { release.countDown(); pool.shutdownNow() }
}
