import com.altamam.app.security.BackupByteLimits
import java.io.RandomAccessFile
import java.nio.file.Files
fun main() {
    val file = Files.createTempFile("altamam-digest-probe", ".altamam").toFile()
    try {
        RandomAccessFile(file,"rw").use { it.setLength(64L*1024*1024) }
        val digest = BackupByteLimits.sha256File(file)
        println("64 MiB archive SHA-256: $digest; JVM max heap=${Runtime.getRuntime().maxMemory()}")
        check(digest == "3b6a07d0d404fab4e23b6d34bc6696a6a312dd92821332385e5af7c01c421351")
    } finally { file.delete() }
}
