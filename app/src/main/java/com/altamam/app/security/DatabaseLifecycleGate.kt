package com.altamam.app.security

import java.util.concurrent.locks.ReentrantReadWriteLock

/** Experimental, process-local gate. Every fixture handle must be opened and closed
 * inside a lease. Not a replacement for cross-process coordination or a production router.
 * Busy callers fail immediately; migration must be explicitly retried when all leases drain.
 */
internal class DatabaseLifecycleGate {
    private val lock = ReentrantReadWriteLock()

    fun <T> withDatabase(action: () -> T): T {
        check(!lock.isWriteLockedByCurrentThread && lock.readHoldCount == 0) { "Nested database lease" }
        val lease = lock.readLock()
        check(lease.tryLock()) { "Database maintenance in progress" }
        try { return action() } finally { lease.unlock() }
    }

    fun <T> withMigration(action: () -> T): T {
        check(!lock.isWriteLockedByCurrentThread && lock.readHoldCount == 0) { "Nested migration lease" }
        val lease = lock.writeLock()
        check(lease.tryLock()) { "Database operations in progress" }
        try { return action() } finally { lease.unlock() }
    }
}
