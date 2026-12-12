package com.altamam.app.util

import java.io.File
import java.time.Instant

/** Bounded private journal of fixed diagnostic labels, never arbitrary Logcat. */
internal class FieldRuntimeJournal(private val directory: File, private val maxBytes: Int = 65536) {
    private val current = File(directory, "current.log")
    private val previous = File(directory, "previous.log")
    private val event = Regex("[A-Z][A-Z0-9_]{0,79}( type=[A-Za-z0-9_.$]{1,180})?")
    private val line = Regex("[0-9TZ:.+-]{1,40} (OK|ERROR) [A-Z][A-Z0-9_]{0,79}( type=[A-Za-z0-9_.$]{1,180})?")
    init { require(maxBytes in 512..65536) }

    @Synchronized
    fun append(failed: Boolean, message: String) {
        if (!event.matches(message)) return
        val entry = "${Instant.now()} ${if (failed) "ERROR" else "OK"} $message\n"
        val bytes = entry.toByteArray(Charsets.UTF_8)
        if (!directory.isDirectory && !directory.mkdirs()) return
        if (current.length() + bytes.size > maxBytes) {
            if (previous.exists() && !previous.delete()) return
            if (current.exists() && !current.renameTo(previous)) return
        }
        current.appendBytes(bytes)
    }

    @Synchronized
    fun snapshot(): String = buildString {
        for (file in listOf(previous, current)) {
            if (!file.isFile || file.length() !in 1L..maxBytes.toLong()) continue
            // Read no more than the bound even if the file changed unexpectedly.
            val data = file.inputStream().use { it.readNBytes(maxBytes + 1) }
            if (data.size > maxBytes) continue
            val text = data.toString(Charsets.UTF_8)
            // Drop incomplete trailing records after abrupt process death.
            text.substringBeforeLast('\n', "").lineSequence()
                .filter { line.matches(it) }.forEach { append(it).append('\n') }
        }
    }
}
