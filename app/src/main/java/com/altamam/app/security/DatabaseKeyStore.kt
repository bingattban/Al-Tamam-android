package com.altamam.app.security

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.security.KeyStore
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

/** Preparation only: not called by the production SQLite helper. A missing key is never repaired silently. */
internal class DatabaseKeyStore(context: Context, private val identity: String) {
    init { require(identity.matches(Regex("[A-Za-z0-9_-]{1,80}"))) }
    private val alias = "altamam_db_wrap_v1_$identity"
    private val root = context.noBackupFilesDir
    private val folder = File(root, "database_keys")
    private val envelope = File(folder, "$identity.enc")
    private val lockFile = File(folder, "$identity.lock")

    private fun keyStore() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    private fun wrappingKey(create: Boolean): SecretKey {
        val store = keyStore()
        (store.getKey(alias, null) as? SecretKey)?.let { return it }
        check(create && !store.containsAlias(alias)) { "Database wrapping key unavailable" }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setKeySize(256).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true).build())
        }.generateKey()
    }

    private fun <T> locked(action: () -> T): T = synchronized(processLock) {
        check(root.isDirectory) { "Database key root unavailable" }
        check(folder.isDirectory || folder.mkdirs()) { "Database key folder unavailable" }
        check(!Files.isSymbolicLink(folder.toPath()) && folder.canonicalFile == File(root.canonicalFile, "database_keys")) { "Invalid database key folder" }
        for (file in listOf(lockFile, envelope)) {
            check(!entryExists(file) || Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS)) { "Invalid database key entry" }
        }
        RandomAccessFile(lockFile, "rw").use { handle -> handle.channel.lock().use { action() } }
    }

    /** Caller must hold exclusive database lifecycle ownership; never call this for an existing DB. */
    fun createForNewDatabase(database: File): ByteArray = locked {
        check(!entryExists(database) && listOf("-wal", "-shm", "-journal").none { entryExists(File(database.path + it)) }) {
            "Database or sidecar already exists"
        }
        check(!envelope.exists() && !entryExists(envelope)) { "Database key already exists" }
        // A wrapping alias left by an interrupted creation is safe to reuse; no data key has been published.
        val dataKey = DatabaseKeyEnvelope.generate()
        try {
            val wrapped = DatabaseKeyEnvelope.wrap(dataKey, wrappingKey(true), identity)
            publishDatabaseKeyEnvelope(envelope, wrapped)
            dataKey
        } catch (e: Throwable) { dataKey.fill(0); throw e }
    }

    /** No key generation, fallback or replacement on this path. Caller wipes returned bytes. */
    fun loadExisting(): ByteArray = locked {
        check(Files.isRegularFile(envelope.toPath(), LinkOption.NOFOLLOW_LINKS)) { "Database key unavailable" }
        val bytes = ByteArray(DatabaseKeyEnvelope.SIZE)
        envelope.inputStream().use { input ->
            java.io.DataInputStream(input).readFully(bytes)
            check(input.read() == -1) { "Invalid database key envelope length" }
        }
        // Recover a publication interrupted after rename without generating a new key.
        syncDatabaseKeyLocation(envelope)
        DatabaseKeyEnvelope.unwrap(bytes, wrappingKey(false), identity)
    }

    companion object { private val processLock = Any() }
}

private fun entryExists(file: File) = Files.exists(file.toPath(), LinkOption.NOFOLLOW_LINKS)

/** Persist both the envelope entry and its containing directory entry before exposing the key. */
internal fun syncDatabaseKeyLocation(
    envelope: File,
    syncDirectory: (File) -> Unit = ::forceKeyDirectory
) {
    val folder = requireNotNull(envelope.parentFile)
    syncDirectory(folder)
    syncDirectory(requireNotNull(folder.parentFile))
}

private fun forceKeyDirectory(directory: File) =
    FileChannel.open(directory.toPath(), StandardOpenOption.READ).use { it.force(true) }

/** Caller owns the same exclusive lock as key creation. Never overwrite an existing envelope.
 * If rename succeeds but directory synchronization fails, preserve the envelope for explicit
 * loadExisting recovery; callers must not open/create a database on the failing path.
 */
internal fun publishDatabaseKeyEnvelope(
    envelope: File,
    wrapped: ByteArray,
    syncDirectory: (File) -> Unit = ::forceKeyDirectory
) {
    require(wrapped.size == DatabaseKeyEnvelope.SIZE)
    check(!envelope.exists() && !entryExists(envelope)) { "Database key already exists" }
    val folder = requireNotNull(envelope.parentFile)
    val temp = File.createTempFile("pending_", ".tmp", folder)
    try {
        FileOutputStream(temp).use { out -> out.write(wrapped); out.fd.sync() }
        Files.move(temp.toPath(), envelope.toPath(), StandardCopyOption.ATOMIC_MOVE)
        syncDatabaseKeyLocation(envelope, syncDirectory)
    } finally { temp.delete() }
}
