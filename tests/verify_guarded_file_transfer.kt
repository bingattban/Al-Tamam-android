import com.altamam.app.util.GuardedFileTransfer
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files

fun main() {
    val root = Files.createTempDirectory("file-transfer-test").toFile()
    val data = ByteArray(180_000) { (it % 251).toByte() }
    var checks = 0
    var published = false
    fun test(name: String, block: () -> Unit) { block(); check(root.listFiles()!!.isEmpty()); println("PASS $name") }
    try {
        test("staged success and cleanup") {
            val result = GuardedFileTransfer.staged(root, ".xlsx", { checks++ }, { it.writeBytes(data) }) { file ->
                check(file.parentFile == root); check(file.readBytes().contentEquals(data)); 42
            }
            check(result == 42 && checks == 2)
        }
        test("denied access creates no temp or destination") {
            published = false
            check(runCatching { GuardedFileTransfer.staged(root, ".pdf", { error("denied") }, { error("unexpected generation") }) { published = true } }.isFailure)
            check(!published)
        }
        test("failed generation does not publish") {
            published = false
            check(runCatching { GuardedFileTransfer.staged(root, ".pdf", {}, { it.writeBytes(data); throw IOException("generation") }) { published = true } }.isFailure)
            check(!published)
        }
        test("session changes during generation") {
            published = false
            var allowed = true
            check(runCatching { GuardedFileTransfer.staged(root, ".pdf", { check(allowed) }, { it.writeBytes(data); allowed = false }) { published = true } }.isFailure)
            check(!published)
        }
        test("destination failure removes private temp") {
            check(runCatching { GuardedFileTransfer.staged(root, ".pdf", {}, { it.writeBytes(data) }) { throw IOException("publish") } }.isFailure)
        }
        test("startup cleanup preserves live previews and exports") {
            val oldPreview = File(root, "altamam_preview_legacy.pdf").apply { writeText("old") }
            val oldExport = File(root, "altamam_export_legacy.xlsx").apply { writeText("old") }
            val unrelated = File(root, "other.pdf").apply { writeText("keep") }
            val livePreview = File.createTempFile(GuardedFileTransfer.previewPrefix, ".pdf", root)
            GuardedFileTransfer.staged(root, ".xlsx", {}, { it.writeBytes(data) }) { liveExport ->
                GuardedFileTransfer.cleanupStale(root)
                check(!oldPreview.exists() && !oldExport.exists())
                check(unrelated.exists() && livePreview.exists() && liveExport.readBytes().contentEquals(data))
            }
            unrelated.delete(); livePreview.delete()
        }
        test("report cleanup reports failure and still attempts remaining stale files") {
            val blocked = object : File(root, "altamam_preview_old.pdf") {
                override fun isFile() = true
                override fun exists() = true
                override fun delete() = false
            }
            val removable = File(root, "altamam_export_old.xlsx").apply { writeText("old") }
            val cache = object : File(root.path) {
                override fun listFiles(): Array<File> = arrayOf(blocked, removable)
            }
            check(runCatching { GuardedFileTransfer.cleanupStale(cache) }.exceptionOrNull() is IOException)
            check(!removable.exists())
            val invalid = File(root, "invalid-cache").apply { writeText("not a directory") }
            try {
                check(runCatching { GuardedFileTransfer.cleanupStale(invalid) }.exceptionOrNull() is IOException)
            } finally { invalid.delete() }
        }
        test("camera cleanup preserves live captures and unrelated files") {
            val first = GuardedFileTransfer.createCameraCapture(root).apply { writeText("first") }
            val second = GuardedFileTransfer.createCameraCapture(root).apply { writeText("second") }
            val dir = first.parentFile!!
            val legacy = File(dir, "scan_123.jpg").apply { writeText("old") }
            val previous = File(dir, "scan_old_process_456.jpg").apply { writeText("old") }
            val unrelated = File(dir, "other.jpg").apply { writeText("keep") }
            val directory = File(dir, "scan_directory.jpg").apply { mkdir() }
            repeat(2) { GuardedFileTransfer.cleanupStaleCamera(root) }
            check(first.readText() == "first" && second.readText() == "second")
            check(!legacy.exists() && !previous.exists())
            check(unrelated.readText() == "keep" && directory.isDirectory)
            first.delete(); second.delete(); unrelated.delete(); directory.delete(); dir.delete()
        }
        test("invalid camera cache is reported") {
            GuardedFileTransfer.cleanupStaleCamera(root)
            val invalid = File(root, "attendance_camera").apply { writeText("not a directory") }
            try {
                check(runCatching { GuardedFileTransfer.createCameraCapture(root) }.exceptionOrNull() is IOException)
                check(runCatching { GuardedFileTransfer.cleanupStaleCamera(root) }.exceptionOrNull() is IOException)
            } finally { invalid.delete() }
        }
        test("guarded output preserves bytes and does not own destination") {
            val out = ByteArrayOutputStream()
            var closed = false
            val sink = object : OutputStream() {
                override fun write(b: Int) { out.write(b) }
                override fun write(b: ByteArray, off: Int, len: Int) {
                    check(len <= 65536); out.write(b, off, len)
                }
                override fun close() { closed = true }
            }
            val guarded = GuardedFileTransfer.guardedOutput(sink) {}
            guarded.write(7); guarded.write(data, 3, data.size - 3); guarded.flush(); guarded.close()
            check(!closed && out.toByteArray().contentEquals(byteArrayOf(7) + data.copyOfRange(3, data.size)))
        }
        test("guarded output stops after revocation during write") {
            var allowed = true
            var written = 0
            val sink = object : OutputStream() {
                override fun write(b: Int) = error("unexpected")
                override fun write(b: ByteArray, off: Int, len: Int) { written += len; allowed = false }
            }
            val guarded = GuardedFileTransfer.guardedOutput(sink) { check(allowed) }
            check(runCatching { guarded.write(data) }.isFailure && written == 65536)
            check(runCatching { guarded.flush() }.isFailure)
        }
        test("guarded output detects revocation during flush and rejects invalid ranges") {
            var allowed = true
            val sink = object : ByteArrayOutputStream() { override fun flush() { allowed = false } }
            val guarded = GuardedFileTransfer.guardedOutput(sink) { check(allowed) }
            for ((off, len) in listOf(-1 to 1, 0 to -1, 1 to Int.MAX_VALUE, data.size to 1)) {
                check(runCatching { guarded.write(data, off, len) }.exceptionOrNull() is IndexOutOfBoundsException)
            }
            check(runCatching { guarded.flush() }.isFailure)
        }
        test("copy all bytes unchanged") {
            val out = ByteArrayOutputStream()
            GuardedFileTransfer.copy(ByteArrayInputStream(data), out) {}
            check(out.toByteArray().contentEquals(data))
        }
        test("revocation stops before next chunk") {
            var allowed = true
            val sink = object : ByteArrayOutputStream() {
                override fun write(b: ByteArray, off: Int, len: Int) { super.write(b, off, len); allowed = false }
            }
            check(runCatching { GuardedFileTransfer.copy(ByteArrayInputStream(data), sink) { check(allowed) } }.isFailure)
            check(sink.size() == 64 * 1024)
        }
        test("flush failure propagates") {
            val sink = object : ByteArrayOutputStream() { override fun flush() { throw IOException("flush") } }
            check(runCatching { GuardedFileTransfer.copy(ByteArrayInputStream(data), sink) {} }.isFailure)
        }
        test("revocation during flush fails operation") {
            var allowed = true
            val sink = object : ByteArrayOutputStream() { override fun flush() { allowed = false } }
            check(runCatching { GuardedFileTransfer.copy(ByteArrayInputStream(data), sink) { check(allowed) } }.isFailure)
        }
        test("denied guarded read never calls provider") {
            var reads = 0
            val input = object : InputStream() { override fun read(): Int { reads++; return 1 } }
            val guarded = GuardedFileTransfer.guardedInput(input) { error("denied") }
            check(runCatching { guarded.read() }.isFailure && reads == 0)
        }
        test("revocation inside provider read rejects returned bytes") {
            var allowed = true
            val input = object : ByteArrayInputStream(data) {
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    val n = super.read(b, off, len); allowed = false; return n
                }
            }
            val guarded = GuardedFileTransfer.guardedInput(input) { check(allowed) }
            check(runCatching { guarded.read(ByteArray(100)) }.isFailure)
        }
        test("failed read clears only the requested region") {
            for (mode in listOf("revoked", "throw", "invalid")) {
                var allowed = true
                val input = object : InputStream() {
                    override fun read() = -1
                    override fun read(b: ByteArray, off: Int, len: Int): Int {
                        b.fill(99, off, off + len)
                        when (mode) {
                            "revoked" -> allowed = false
                            "throw" -> throw IOException("provider failure")
                        }
                        return if (mode == "invalid") len + 1 else len
                    }
                }
                val output = ByteArray(12) { 7 }
                val guarded = GuardedFileTransfer.guardedInput(input) { check(allowed) }
                check(runCatching { guarded.read(output, 3, 5) }.isFailure)
                check(output.contentEquals(byteArrayOf(7, 7, 7, 0, 0, 0, 0, 0, 7, 7, 7, 7)))
            }
        }
        test("invalid range and zero-length read never reach provider") {
            var calls = 0
            var allowed = true
            val input = object : InputStream() {
                override fun read() = -1
                override fun read(b: ByteArray, off: Int, len: Int): Int { calls++; return -1 }
            }
            val guarded = GuardedFileTransfer.guardedInput(input) { check(allowed) }
            val bytes = ByteArray(4) { 7 }
            for ((offset, length) in listOf(-1 to 1, 1 to -1, 3 to 2, Int.MAX_VALUE to 1)) {
                check(runCatching { guarded.read(bytes, offset, length) }.exceptionOrNull() is IndexOutOfBoundsException)
            }
            check(guarded.read(bytes, 4, 0) == 0 && calls == 0)
            allowed = false
            check(runCatching { guarded.read(bytes, 0, 0) }.isFailure)
            check(calls == 0 && bytes.all { it == 7.toByte() })
        }
        test("availability mark and reset require authorization") {
            for (operation in listOf("available", "mark", "reset")) {
                var allowed = true
                var calls = 0
                val input = object : ByteArrayInputStream(data) {
                    override fun available(): Int { calls++; allowed = false; return 1 }
                    override fun mark(readAheadLimit: Int) { calls++; allowed = false }
                    override fun reset() { calls++; allowed = false }
                }
                val guarded = GuardedFileTransfer.guardedInput(input) { check(allowed) }
                fun invoke() { when (operation) { "available" -> guarded.available(); "mark" -> guarded.mark(1); else -> guarded.reset() } }
                check(runCatching { invoke() }.isFailure && calls == 1)
                check(runCatching { invoke() }.isFailure && calls == 1)
            }
            val invalid = object : InputStream() { override fun read() = -1; override fun available() = -1 }
            check(runCatching { GuardedFileTransfer.guardedInput(invalid) {}.available() }.exceptionOrNull() is IOException)
            val ordinary = GuardedFileTransfer.guardedInput(ByteArrayInputStream(byteArrayOf(1, 2))) {}
            check(ordinary.available() == 2)
            ordinary.mark(2); check(ordinary.read() == 1); ordinary.reset(); check(ordinary.read() == 1)
        }
        test("revocation at EOF is rejected") {
            var allowed = true
            val input = object : InputStream() { override fun read(): Int { allowed = false; return -1 } }
            check(runCatching { GuardedFileTransfer.guardedInput(input) { check(allowed) }.read() }.isFailure)
        }
        test("guarded skip and unconditional close") {
            var allowed = true
            var closed = false
            val input = object : ByteArrayInputStream(data) {
                override fun skip(n: Long): Long { val result = super.skip(n); allowed = false; return result }
                override fun close() { closed = true }
            }
            val guarded = GuardedFileTransfer.guardedInput(input) { check(allowed) }
            check(runCatching { guarded.skip(5) }.isFailure)
            guarded.close(); check(closed)
        }
        test("guarded single read rejects invalid byte values") {
            for (bad in listOf(-2, 256, Int.MAX_VALUE)) {
                val input = object : InputStream() { override fun read() = bad }
                check(runCatching { GuardedFileTransfer.guardedInput(input) {}.read() }.exceptionOrNull() is IOException)
            }
            for (valid in listOf(-1, 0, 255)) {
                val input = object : InputStream() { override fun read() = valid }
                check(GuardedFileTransfer.guardedInput(input) {}.read() == valid)
            }
        }
        test("guarded skip rejects invalid progress and does not delegate nonpositive counts") {
            for (bad in listOf(-1L, 11L, Long.MAX_VALUE)) {
                val input = object : InputStream() {
                    override fun read() = -1
                    override fun skip(n: Long) = bad
                }
                check(runCatching { GuardedFileTransfer.guardedInput(input) {}.skip(10) }.exceptionOrNull() is IOException)
            }
            val input = object : InputStream() {
                override fun read() = -1
                override fun skip(n: Long): Long { check(n > 0); return n }
            }
            val guarded = GuardedFileTransfer.guardedInput(input) {}
            check(guarded.skip(-1) == 0L && guarded.skip(0) == 0L && guarded.skip(10) == 10L)
            check(runCatching { GuardedFileTransfer.guardedInput(input) { error("denied") }.skip(0) }.isFailure)
        }
        test("bounded read at exact limit and empty input") {
            val read = GuardedFileTransfer.readBounded(ByteArrayInputStream(data), data.size, { error("limit") }) {}
            check(read.contentEquals(data))
            check(GuardedFileTransfer.readBounded(ByteArrayInputStream(byteArrayOf()), 0, { error("limit") }) {}.isEmpty())
        }
        test("bounded read ignores provider available metadata") {
            val input = object : ByteArrayInputStream(data) { override fun available() = 0 }
            val result = GuardedFileTransfer.readBounded(input, data.size, { error("limit") }) {}
            check(result.contentEquals(data))
        }
        test("bounded read rejects one byte above limit") {
            val failure = IOException("limit")
            val result = runCatching { GuardedFileTransfer.readBounded(ByteArrayInputStream(data), data.size - 1, { failure }) {} }
            check(result.exceptionOrNull() === failure)
        }
        test("bounded read irregular short chunks and partial last chunk") {
            val input = object : ByteArrayInputStream(data) {
                override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, minOf(len, 1031))
            }
            check(GuardedFileTransfer.readBounded(input, data.size, { error("limit") }) {}.contentEquals(data))
            for (length in listOf(1, 65535, 65536, 65537, 131073)) {
                val expected = data.copyOf(length)
                check(GuardedFileTransfer.readBounded(ByteArrayInputStream(expected), length, { error("limit") }) {}.contentEquals(expected))
            }
        }
        test("bounded read rejects invalid provider count") {
            for (bad in listOf(-2, 65537)) {
                val input = object : InputStream() {
                    override fun read() = -1
                    override fun read(b: ByteArray, off: Int, len: Int) = bad
                }
                check(runCatching { GuardedFileTransfer.readBounded(input, 100000, { error("limit") }) {} }.exceptionOrNull() is IOException)
            }
        }
        test("bounded read rechecks access after result assembly") {
            var n = 0
            val input = ByteArrayInputStream(byteArrayOf(42))
            check(runCatching { GuardedFileTransfer.readBounded(input, 1, { error("limit") }) { check(++n < 7) } }.isFailure)
            check(n == 7)
        }
        test("non-progressing input does not spin") {
            val input = object : InputStream() {
                override fun read() = 0
                override fun read(b: ByteArray, off: Int, len: Int) = 0
            }
            check(runCatching { GuardedFileTransfer.copy(input, ByteArrayOutputStream()) {} }.exceptionOrNull() is IOException)
            check(runCatching { GuardedFileTransfer.readBounded(input, 10, { error("limit") }) {} }.exceptionOrNull() is IOException)
        }
        test("copy stops immediately when provider write revokes access") {
            var allowed = true
            var reads = 0
            var writes = 0
            val input = object : ByteArrayInputStream(data) {
                override fun read(b: ByteArray, off: Int, len: Int): Int { reads++; return super.read(b, off, len) }
            }
            val sink = object : OutputStream() {
                override fun write(b: Int) = error("unexpected single write")
                override fun write(b: ByteArray, off: Int, len: Int) { writes++; allowed = false }
                override fun flush() = error("revoked export must not flush")
            }
            check(runCatching { GuardedFileTransfer.copy(input, sink) { check(allowed) } }.isFailure)
            check(reads == 1 && writes == 1)
        }
        test("copy buffer wiped even if provider throws") {
            var captured: ByteArray? = null
            val input = object : ByteArrayInputStream(data) {
                override fun read(b: ByteArray, off: Int, len: Int): Int { captured = b; return super.read(b, off, len) }
            }
            val sink = object : OutputStream() {
                override fun write(b: Int) = error("failure")
                override fun write(b: ByteArray, off: Int, len: Int) = error("failure")
            }
            check(runCatching { GuardedFileTransfer.copy(input, sink) {} }.isFailure)
            check(captured != null && captured!!.all { it == 0.toByte() })
        }
        test("bounded read wipes scratch buffer on success and overflow") {
            for (limit in listOf(data.size, data.size - 1)) {
                var captured: ByteArray? = null
                val input = object : ByteArrayInputStream(data) {
                    override fun read(b: ByteArray, off: Int, len: Int): Int { captured = b; return super.read(b, off, len) }
                }
                val result = runCatching { GuardedFileTransfer.readBounded(input, limit, { IOException("limit") }) {} }
                check(result.isSuccess == (limit == data.size))
                check(captured != null && captured!!.all { it == 0.toByte() })
            }
        }
    } finally { root.deleteRecursively() }
}
