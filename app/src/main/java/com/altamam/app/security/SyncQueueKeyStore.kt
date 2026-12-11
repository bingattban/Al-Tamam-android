package com.altamam.app.security

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.File
import java.io.RandomAccessFile
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption
import java.security.KeyStore
import java.security.MessageDigest
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

/** Dedicated device-local key. This factory is deliberately not connected to attendance writes yet.
 * Checkpoints and aliases are paired; a missing half requires explicit recovery, not regeneration.
 */
internal class SyncQueueKeyStore private constructor(
    private val root: File,
    private val keys: KeyBackend
) {
    constructor(context: Context) : this(context.noBackupFilesDir, AndroidKeys)

    internal interface KeyBackend {
        fun exists(alias: String): Boolean
        fun load(alias: String): SecretKey?
        fun create(alias: String): SecretKey
    }

    private var activeAccountQueue: AttendanceSyncQueue? = null

    /** Legacy laboratory access only. Never import a legacy queue into a new account implicitly. */
    fun open(identity: String, create: Boolean, nowMs: Long, capacity: Int = 256): AttendanceSyncQueue {
        require(!identity.startsWith(ACCOUNT_PREFIX)) { "Reserved account checkpoint namespace" }
        return openInternal(identity, create, nowMs, capacity, null)
    }

    /** One active scoped handle per factory. The future session adapter must own this factory,
     * supply verified account IDs and call closeAccount on logout/revocation. No network auth here. */
    fun openAccount(account: AttendanceSyncQueue.AccountScope, create: Boolean, nowMs: Long,
                    capacity: Int = 256): AttendanceSyncQueue = synchronized(processLock) {
        closeAccount() // Even a failed switch must not keep the previous handle usable.
        openInternal(accountIdentity(account), create, nowMs, capacity, account).also { activeAccountQueue = it }
    }

    fun closeAccount() = synchronized(processLock) {
        val previous = activeAccountQueue
        activeAccountQueue = null
        previous?.close()
    }


    /** Separate explicit provisioning, never reuse the queue key or create a
     * missing half on reopen. Caller owns and closes the returned handle.
     */
    fun openBaseline(account: AttendanceSyncQueue.AccountScope, create: Boolean): AttendanceBaselineStore =
        synchronized(processLock) {
            val base=root.canonicalFile
            check(base.isDirectory)
            val folder=File(base,"attendance_baselines")
            if (create) check(folder.isDirectory || folder.mkdir())
            check(folder.isDirectory && folder.canonicalFile==folder)
            FileChannel.open(base.toPath(),StandardOpenOption.READ).use { it.force(true) }
            val identity=accountIdentity(account)
            val target=File(folder,"$identity.baseline")
            val alias="altamam_attendance_baseline_v1_$identity"
            val provision=File(folder,"$identity.provision.lock")
            check(!java.nio.file.Files.isSymbolicLink(provision.toPath()) &&
                !java.nio.file.Files.isSymbolicLink(target.toPath()))
            RandomAccessFile(provision,"rw").use { guard ->
                guard.channel.lock().use {
                    val key=if (create) {
                        check(!target.exists() && !keys.exists(alias))
                        keys.create(alias)
                    } else {
                        check(target.isFile && keys.exists(alias))
                        checkNotNull(keys.load(alias))
                    }
                    AttendanceBaselineStore(target,account,key,create)
                }
            }
        }

    private fun openInternal(identity: String, create: Boolean, nowMs: Long, capacity: Int,
                             account: AttendanceSyncQueue.AccountScope?): AttendanceSyncQueue {
        require(identity.matches(Regex("[A-Za-z0-9_-]{1,80}")))
        require(nowMs >= 0 && capacity in 1..1024)
        val folder = File(root, "sync_checkpoints")
        return synchronized(processLock) {
            check(root.isDirectory)
            if (create) check(folder.isDirectory || folder.mkdirs())
            check(folder.isDirectory && folder.canonicalFile == File(root.canonicalFile, "sync_checkpoints"))
            FileChannel.open(root.toPath(), StandardOpenOption.READ).use { it.force(true) }
            val file = File(folder, "$identity.sync")
            val alias = aliasFor(identity)
            // Lock provisioning as well as checkpoint use. The queue retains its own file lock.
            RandomAccessFile(File(folder, "$identity.provision.lock"), "rw").use { guard ->
                guard.channel.lock().use {
                    val key = if (create) {
                        check(!file.exists() && !keys.exists(alias)) { "Sync checkpoint or key already exists" }
                        keys.create(alias)
                    } else {
                        check(file.isFile && keys.exists(alias)) { "Sync checkpoint or key unavailable" }
                        checkNotNull(keys.load(alias)) { "Sync key unavailable" }
                    }
                    check(key.algorithm.equals("AES", ignoreCase = true)) { "Invalid sync key type" }
                    // No fallback; if creation fails after key generation, preserve the alias for review.
                    if (account == null) AttendanceSyncQueue.encryptedDurable(file, create, nowMs, key, capacity)
                    else AttendanceSyncQueue.encryptedDurableForAccount(file, create, nowMs, key, capacity, account)
                }
            }
        }
    }

    internal object AndroidKeys : KeyBackend {
        private fun store() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        override fun exists(alias: String) = store().containsAlias(alias)
        override fun load(alias: String) = store().getKey(alias, null) as? SecretKey
        override fun create(alias: String): SecretKey {
            check(!exists(alias))
            return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
                init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setKeySize(256).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setRandomizedEncryptionRequired(true).build())
            }.generateKey()
        }
    }

    companion object {
        private val processLock = Any()
        private const val ACCOUNT_PREFIX = "account_v1_"
        internal fun accountIdentity(account: AttendanceSyncQueue.AccountScope): String {
            val input = "altamam-sync-account-v1:${account.organizationId}:${account.actorId}"
            val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
            return ACCOUNT_PREFIX + digest.joinToString("") { "%02x".format(it.toInt() and 255) }
        }
        internal fun aliasFor(identity: String): String {
            require(identity.matches(Regex("[A-Za-z0-9_-]{1,80}")))
            return "altamam_sync_checkpoint_v1_$identity"
        }
        internal fun forTest(root: File, keys: KeyBackend) = SyncQueueKeyStore(root, keys)
    }
}
