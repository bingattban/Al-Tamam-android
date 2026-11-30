package com.altamam.app.security

import java.io.File
import java.io.InputStream
import java.security.MessageDigest

/** ALTAMAM1/2 share the same wire layout. Bound allocation before reading private files. */
internal object BackupByteLimits {
    const val OVERHEAD = 8 + 16 + 12 + 16
    const val MAX_ARCHIVE_BYTES = 64 * 1024 * 1024
    const val MAX_PLAINTEXT_BYTES = MAX_ARCHIVE_BYTES - OVERHEAD

    fun readFile(file: File, min: Int = OVERHEAD, max: Int = MAX_ARCHIVE_BYTES): ByteArray =
        file.inputStream().use { readExact(it, file.length(), min, max) }

    /** Hash an existing archive with bounded scratch memory, without allocating the archive.
     * Check the observed length and EOF against the initial size. */
    fun sha256File(file: File): String = file.inputStream().use {
        sha256Exact(it, file.length())
    }

    internal fun sha256Exact(input: InputStream, size: Long): String {
        require(size in OVERHEAD.toLong()..MAX_ARCHIVE_BYTES.toLong()) { "حجم ملف النسخة الاحتياطية غير صالح" }
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(64 * 1024)
        try {
            var remaining = size
            while (remaining > 0) {
                val count = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                require(count > 0 && count <= remaining && count <= buffer.size) { "ملف ناقص أو تعذر قراءته" }
                digest.update(buffer, 0, count)
                remaining -= count
            }
            require(input.read() == -1) { "تغير حجم الملف أثناء القراءة" }
            return digest.digest().joinToString("") { "%02x".format(it) }
        } finally { buffer.fill(0) }
    }

    /** Verify the staged bytes before publishing or pruning recovery points.
     * Bounded scratch space; this is a read-back check, not a power-loss guarantee. */
    fun verifyWrittenFile(file: File, expected: ByteArray) {
        check(file.length() == expected.size.toLong()) { "حجم الملف المكتوب غير مطابق" }
        file.inputStream().use { input ->
            val buffer = ByteArray(8192)
            var offset = 0
            while (offset < expected.size) {
                val count = input.read(buffer, 0, minOf(buffer.size, expected.size - offset))
                check(count > 0) { "تعذر قراءة الملف المكتوب" }
                for (i in 0 until count) {
                    check(buffer[i] == expected[offset + i]) { "محتوى الملف المكتوب غير مطابق" }
                }
                offset += count
            }
            check(input.read() == -1) { "تغير حجم الملف المكتوب" }
        }
    }

    /** A known-size private file may be read without a growing buffer or a second full copy.
     * Reject a file that shrinks or grows during the read. Authentication remains mandatory. */
    internal fun readExact(input: InputStream, size: Long, min: Int, max: Int): ByteArray {
        require(min >= 0 && max >= min && size in min.toLong()..max.toLong()) { "حجم الملف غير صالح" }
        val bytes = ByteArray(size.toInt())
        try {
            var offset = 0
            while (offset < bytes.size) {
                val count = input.read(bytes, offset, bytes.size - offset)
                require(count > 0 && count <= bytes.size - offset) { "ملف ناقص أو تعذر قراءته" }
                offset += count
            }
            require(input.read() == -1) { "تغير حجم الملف أثناء القراءة" }
            return bytes
        } catch (failure: Throwable) {
            bytes.fill(0)
            throw failure
        }
    }
}
