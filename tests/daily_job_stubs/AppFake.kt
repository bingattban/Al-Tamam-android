package com.altamam.app
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
class AlTamamApp {
    @Volatile var calls = 0
    @Volatile var fail = false
    @Volatile var entered: CountDownLatch? = null
    @Volatile var release: CountDownLatch? = null
    @Volatile var interrupted = false
    internal fun runDailyMaintenance() {
        calls++
        entered?.countDown()
        try { release?.let { check(it.await(10, TimeUnit.SECONDS)) } }
        catch (e: InterruptedException) { interrupted = true; throw e }
        if (fail) error("test failure")
    }
    companion object { val instance = AlTamamApp() }
}
