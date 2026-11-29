package com.altamam.app.security

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.File
import java.io.FileOutputStream
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.KeyStore
import java.time.LocalDate
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Persist the directory entry as well as the file contents before trusting publication. */
internal fun syncBackupDirectory(folder: File) {
    FileChannel.open(folder.toPath(), StandardOpenOption.READ).use { it.force(true) }
}

/** Device-protected configuration; exported daily files use the ordinary portable ALTAMAM2 format. */
internal class DailyBackupStore(context: Context) {
    private val folder = File(context.noBackupFilesDir, "daily_backups")
    private val config = File(folder, "credential.enc")
    private val alias = "altamam_daily_backup_wrap_v1"
    val configured: Boolean get() = config.isFile

    private fun key(create: Boolean): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(alias, null) as? SecretKey)?.let { return it }
        check(create) { "Daily backup wrapping key unavailable" }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setKeySize(256).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true).build())
        }.generateKey()
    }

    fun configure(passphrase: String) {
        require(passphrase.length >= 12)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key(true))
        check(cipher.iv.size == 12)
        val plain = passphrase.toByteArray(Charsets.UTF_8)
        try { atomicWrite(config, cipher.iv + cipher.doFinal(plain)) } finally { plain.fill(0) }
    }

    fun passphrase(): String {
        val bytes = BackupByteLimits.readFile(config, min = 29, max = 65536)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(false), GCMParameterSpec(128, bytes.copyOfRange(0, 12)))
        val plain = cipher.doFinal(bytes, 12, bytes.size - 12)
        return try { String(plain, Charsets.UTF_8) } finally { plain.fill(0) }
    }

    fun forDay(day: LocalDate): File = File(folder, "daily_$day.altamam")
    fun copies(): List<File> {
        if (!folder.exists()) return emptyList()
        val files = checkNotNull(folder.listFiles()) { "تعذر قراءة مجلد النسخ اليومية" }
        return files.filter { f ->
        f.isFile && f.name.startsWith("daily_") && f.name.endsWith(".altamam") &&
            runCatching { LocalDate.parse(f.name.removePrefix("daily_").removeSuffix(".altamam")) }.isSuccess
        }.sortedByDescending { it.name }
    }

    fun save(day: LocalDate, encrypted: ByteArray) {
        atomicWrite(forDay(day), encrypted)
    }

    /** Retry retention even when today's snapshot already exists. */
    fun prune(delete: (File) -> Boolean = { it.delete() }) {
        for (old in copies().drop(7).asReversed()) {
            check(delete(old) || !old.exists()) { "تعذر حذف نسخة يومية قديمة" }
        }
    }

    private fun atomicWrite(target: File, bytes: ByteArray) {
        check(folder.isDirectory || folder.mkdirs()) { "Daily backup folder unavailable" }
        // Persist the directory itself if it was just created (also safe on retry).
        syncBackupDirectory(requireNotNull(folder.parentFile))
        val temp = File.createTempFile("pending_", ".tmp", folder)
        try {
            FileOutputStream(temp).use { out -> out.write(bytes); out.flush(); out.fd.sync() }
            BackupByteLimits.verifyWrittenFile(temp, bytes)
            Files.move(temp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            syncBackupDirectory(folder)
        } finally { temp.delete() }
    }
}
