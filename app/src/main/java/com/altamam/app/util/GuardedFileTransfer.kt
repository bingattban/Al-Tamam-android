package com.altamam.app.util

import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID

/** File generation is private; the external destination is opened only after generation and validation. */
internal object GuardedFileTransfer {
    // All app components run in one process. A fresh token separates live files from crash remnants.
    private val processToken = UUID.randomUUID().toString()
    internal val previewPrefix = "altamam_preview_${processToken}_"
    private val exportPrefix = "altamam_export_${processToken}_"

    private val cameraPrefix = "scan_${processToken}_"

    fun createCameraCapture(cacheDir: File): File {
        val dir = File(cacheDir, "attendance_camera")
        if (!dir.isDirectory && !dir.mkdirs() && !dir.isDirectory) throw IOException("Camera cache unavailable")
        return File.createTempFile(cameraPrefix, ".jpg", dir)
    }

    /** A new Activity must never delete another live Activity's capture. */
    fun cleanupStaleCamera(cacheDir: File) {
        val dir = File(cacheDir, "attendance_camera")
        if (!dir.exists()) return
        val files = dir.listFiles() ?: throw IOException("Camera cache unavailable")
        var failed = false
        for (file in files) {
            val name = file.name
            if (file.isFile && name.startsWith("scan_") && name.endsWith(".jpg") && !name.startsWith(cameraPrefix)) {
                if (!file.delete() && file.exists()) failed = true
            }
        }
        if (failed) throw IOException("Camera cache cleanup failed")
    }

    fun cleanupStale(cacheDir: File) {
        if (!cacheDir.exists()) return
        val files = cacheDir.listFiles() ?: throw IOException("Report cache unavailable")
        var failed = false
        for (file in files) {
            val name = file.name
            val preview = name.startsWith("altamam_preview_") && name.endsWith(".pdf") && !name.startsWith(previewPrefix)
            val export = name.startsWith("altamam_export_") && (name.endsWith(".pdf") || name.endsWith(".xlsx")) && !name.startsWith(exportPrefix)
            if (file.isFile && (preview || export) && !file.delete() && file.exists()) failed = true
        }
        // The startup caller records a redacted diagnostic; attempt every stale file first.
        if (failed) throw IOException("Report cache cleanup failed")
    }

    fun <T> staged(cacheDir: File, suffix: String, checkAccess: () -> Unit, generate: (File) -> Unit, publish: (File) -> T): T {
        checkAccess()
        val file = File.createTempFile(exportPrefix, suffix, cacheDir)
        try {
            generate(file)
            checkAccess()
            return publish(file)
        } finally {
            file.delete()
        }
    }

    /** Check around each provider read, including EOF. Closing must always release the provider. */
    fun guardedInput(input: InputStream, checkAccess: () -> Unit): InputStream = object : FilterInputStream(input) {
        override fun read(): Int {
            checkAccess()
            val value = super.read()
            checkAccess()
            if (value !in -1..255) throw IOException("Invalid input stream byte")
            return value
        }

        override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
            if (offset < 0 || length < 0 || offset > bytes.size - length) throw IndexOutOfBoundsException()
            checkAccess()
            if (length == 0) return 0
            try {
                val count = super.read(bytes, offset, length)
                checkAccess()
                if (count == 0) throw IOException("Input stream made no progress")
                if (count < -1 || count > length) throw IOException("Invalid input stream count")
                return count
            } catch (failure: Throwable) {
                // A provider may have written bytes before throwing or revoking access.
                // Clear only the requested region on a failed read.
                bytes.fill(0, offset, offset + length)
                throw failure
            }
        }

        override fun available(): Int {
            checkAccess()
            val count = super.available()
            checkAccess()
            if (count < 0) throw IOException("Invalid input stream availability")
            return count
        }

        override fun mark(readlimit: Int) {
            checkAccess()
            super.mark(readlimit)
            checkAccess()
        }

        override fun reset() {
            checkAccess()
            super.reset()
            checkAccess()
        }

        override fun skip(count: Long): Long {
            checkAccess()
            if (count <= 0) return 0
            val skipped = super.skip(count)
            checkAccess()
            if (skipped < 0 || skipped > count) throw IOException("Invalid input stream skip count")
            return skipped
        }
    }

    /** SAF streams may not report their size. Bound actual bytes without trusting provider metadata.
     * Does not close the input; the caller owns it. */
    fun readBounded(input: InputStream, maxBytes: Int, limitError: () -> Exception, checkAccess: () -> Unit): ByteArray {
        require(maxBytes >= 0)
        checkAccess()
        val guarded = guardedInput(input, checkAccess)
        val buffer = ByteArray(64 * 1024)
        // Fixed-size chunks avoid geometric growth and abandoned backing arrays.
        // Only the final contiguous result is allocated after the size is known.
        val chunks = ArrayList<ByteArray>()
        var total = 0
        try {
            while (true) {
                val count = guarded.read(buffer)
                if (count < 0) break
                if (count > maxBytes - total) throw limitError()
                var offset = 0
                while (offset < count) {
                    val within = total % buffer.size
                    if (within == 0) chunks.add(ByteArray(minOf(buffer.size, maxBytes - total)))
                    val chunk = chunks.last()
                    val copied = minOf(count - offset, chunk.size - within)
                    buffer.copyInto(chunk, within, offset, offset + copied)
                    total += copied
                    offset += copied
                }
            }
            checkAccess()
            val result = ByteArray(total)
            try {
                var offset = 0
                for (chunk in chunks) {
                    val count = minOf(chunk.size, total - offset)
                    chunk.copyInto(result, offset, 0, count)
                    offset += count
                }
                checkAccess()
                return result
            } catch (failure: Throwable) {
                result.fill(0)
                throw failure
            }
        } finally {
            buffer.fill(0)
            chunks.forEach { it.fill(0) }
        }
    }

    /** Non-owning output for native generators. Bound each delegated write and
     * recheck after it; the caller owns closing the destination. */
    fun guardedOutput(output: OutputStream, checkAccess: () -> Unit): OutputStream = object : OutputStream() {
        override fun write(value: Int) {
            checkAccess()
            output.write(value)
            checkAccess()
        }

        override fun write(bytes: ByteArray, offset: Int, length: Int) {
            if (offset < 0 || length < 0 || offset > bytes.size - length) throw IndexOutOfBoundsException()
            if (length == 0) checkAccess()
            var position = offset
            var remaining = length
            while (remaining > 0) {
                val count = minOf(remaining, 64 * 1024)
                checkAccess()
                output.write(bytes, position, count)
                checkAccess()
                position += count
                remaining -= count
            }
        }

        override fun flush() {
            checkAccess()
            output.flush()
            checkAccess()
        }
    }

    /** Does not own either stream. SAF providers may leave a partial destination on failure. */
    fun copy(input: InputStream, output: OutputStream, checkAccess: () -> Unit) {
        val buffer = ByteArray(64 * 1024)
        val guarded = guardedInput(input, checkAccess)
        try {
            while (true) {
                val count = guarded.read(buffer)
                if (count < 0) break
                checkAccess()
                output.write(buffer, 0, count)
                checkAccess()
            }
            checkAccess()
            output.flush()
            checkAccess()
        } finally {
            buffer.fill(0)
        }
    }
}
