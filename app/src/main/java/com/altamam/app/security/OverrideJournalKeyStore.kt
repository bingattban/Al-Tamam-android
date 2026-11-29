package com.altamam.app.security

import android.content.Context
import java.io.File
import java.io.RandomAccessFile
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.time.LocalDate
import java.util.UUID
import com.altamam.app.security.AttendanceSyncQueue as Q
import com.altamam.app.security.AttendanceSyncPreflight as P
import com.altamam.app.security.AttendanceOverridePreflight as O

/** One active session per factory. A future verified session adapter must own the factory,
 * call closeSession on logout/revocation, and never reuse returned sendable requests.
 * Local evidence flags do not authenticate a user. No networking or automatic recovery. */
internal class OverrideJournalKeyStore private constructor(
    private val root: File, private val keys: SyncQueueKeyStore.KeyBackend
) : AutoCloseable {
    constructor(context: Context) : this(context.noBackupFilesDir, SyncQueueKeyStore.AndroidKeys)

    private var active: Session? = null

    /** The underlying journal is not exposed. All operations use the bound session. */
    class Session internal constructor(private val journal: ConfirmedOverrideJournal,
        private val sessionId: UUID) : AutoCloseable {
        fun reserve(request: O.FinalRequest, context: P.WriteContext?, today: LocalDate) =
            journal.reserve(request, sessionId, context, today)
        fun pendingRequests() = journal.pendingRequests()
        fun usage() = journal.usage()
        fun beginLookup(operationId: String, context: Q.ReadContext) = journal.beginLookup(operationId, context, sessionId)
        fun reconcile(lookup: ConfirmedOverrideJournal.Lookup, receipt: Q.Receipt?, context: Q.ReadContext,
            settlement: ConfirmedOverrideJournal.Settlement? = null) =
            journal.reconcile(lookup, receipt, context, sessionId, settlement)
        fun beginFence(operationId: String, context: Q.FenceContext) = journal.beginFence(operationId, context, sessionId)
        fun reconcileFenced(attempt: ConfirmedOverrideJournal.FenceAttempt, context: Q.FenceContext,
            proof: ConfirmedOverrideJournal.FenceProof?, settlement: ConfirmedOverrideJournal.Settlement?) =
            journal.reconcileFenced(attempt, context, sessionId, proof, settlement)
        fun reconcileFenceCommitted(attempt: ConfirmedOverrideJournal.FenceAttempt, context: Q.FenceContext,
            receipt: Q.Receipt?, settlement: ConfirmedOverrideJournal.Settlement?) =
            journal.reconcileFenceCommitted(attempt, context, sessionId, receipt, settlement)
        fun isFenced(operationId: String) = journal.isFenced(operationId)
        override fun close() = journal.close()
        override fun toString() = "OverrideJournalSession(redacted)"
    }

    fun openSession(account: Q.AccountScope, sessionId: UUID, evidence: P.Evidence,
                    create: Boolean): Session = synchronized(processLock) {
        closeSession() // Also invalidate the previous session on a failed switch.
        require(sessionId != UUID(0, 0) && evidence == P.Evidence.CONFIRMED)
        check(root.isDirectory)
        val folder = File(root, "override_journals")
        if (create) check(folder.isDirectory || folder.mkdirs())
        check(folder.isDirectory && folder.canonicalFile == File(root.canonicalFile, "override_journals"))
        FileChannel.open(root.toPath(), StandardOpenOption.READ).use { it.force(true) }
        val id = accountIdentity(account)
        val file = File(folder, "$id.override")
        val guardFile = File(folder, "$id.provision.lock")
        val journalLock = File(folder, "$id.override.lock")
        val alias = aliasFor(account)
        // Private directory only. Reject symlink indirection; no fallback or key regeneration.
        for (path in listOf(file, guardFile, journalLock)) check(!Files.isSymbolicLink(path.toPath()))
        RandomAccessFile(guardFile, "rw").use { guard ->
            checkNotNull(guard.channel.tryLock()).use {
                val key = if (create) {
                    check(!file.exists() && !keys.exists(alias)) { "Override journal or key already exists" }
                    keys.create(alias)
                } else {
                    check(file.isFile && keys.exists(alias)) { "Override journal or key unavailable" }
                    checkNotNull(keys.load(alias)) { "Override key unavailable" }
                }
                check(key.algorithm.equals("AES", true))
                Session(ConfirmedOverrideJournal(file, key, account, create), sessionId).also { active = it }
            }
        }
    }
    fun closeSession() = synchronized(processLock) {
        val previous = active
        active = null
        previous?.close()
        Unit
    }
    override fun close() = closeSession()

    companion object {
        private val processLock = Any()
        internal fun accountIdentity(account: Q.AccountScope): String {
            val text = "altamam-override-account-v1:${account.organizationId}:${account.actorId}"
            return MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it.toInt() and 255) }
        }
        internal fun aliasFor(account: Q.AccountScope) = "altamam_override_journal_v1_${accountIdentity(account)}"
        internal fun forTest(root: File, keys: SyncQueueKeyStore.KeyBackend) = OverrideJournalKeyStore(root, keys)
    }
}
