import com.altamam.app.security.BackupByteLimits
import com.altamam.app.security.SecurityUtils
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.nio.file.Files
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

private fun referenceCipher(salt: ByteArray, iv: ByteArray, pass: String, rounds: Int, mode: Int): Cipher {
    val spec = PBEKeySpec(pass.toCharArray(), salt, rounds, 256)
    val key = try { SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded } finally { spec.clearPassword() }
    return try { Cipher.getInstance("AES/GCM/NoPadding").apply { init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv)) } } finally { key.fill(0) }
}
fun main() {
    var count = 0
    fun test(ok: Boolean, label: String) { check(ok) { label }; count++ }
    fun rejected(block: () -> Unit) = runCatching(block).isFailure
    val pass = "TestPortablePhrase123"
    val sample = "{\"name\":\"أحمد 😀\",\"value\":null}"
    for (version in 1..2) {
        val salt = ByteArray(16) { (it+1).toByte() }; val iv = ByteArray(12) { (it+64).toByte() }
        val old = "ALTAMAM$version".toByteArray(Charsets.US_ASCII) + salt + iv + referenceCipher(salt,iv,pass,if(version==1) 20000 else 210000,Cipher.ENCRYPT_MODE).doFinal(sample.toByteArray())
        test(SecurityUtils.decryptBackup(old, pass)==sample,"legacy $version")
    }
    val result = SecurityUtils.encryptBackup(sample, pass)
    val decoded = referenceCipher(result.copyOfRange(8,24),result.copyOfRange(24,36),pass,210000,Cipher.DECRYPT_MODE).doFinal(result,36,result.size-36)
    test(String(decoded, Charsets.UTF_8)==sample,"independent decoder")
    test(result.size==sample.toByteArray().size+52,"wire length")
    test(SecurityUtils.decryptBackup(SecurityUtils.encryptBackup("",pass),pass)=="","empty")
    val large = "العربية 😀 abc\n".repeat(100_000)
    val largeArchive = SecurityUtils.encryptBackup(large,pass)
    test(largeArchive.size==large.toByteArray().size+52,"large length")
    test(SecurityUtils.decryptBackup(largeArchive,pass)==large,"large round trip")
    for (offset in listOf(0,7,8,24,36,result.lastIndex)) {
        val changed=result.clone().apply { this[offset]=(this[offset].toInt() xor 1).toByte() }
        test(rejected { SecurityUtils.decryptBackup(changed,pass) },"mutation $offset")
    }
    test(rejected { SecurityUtils.decryptBackup(result.copyOf(result.size-1),pass) },"truncation")
    test(rejected { SecurityUtils.decryptBackup(result+byteArrayOf(0),pass) },"appended byte")
    test(rejected { SecurityUtils.decryptBackup(result,"wrong") },"wrong pass")
    test(BackupByteLimits.MAX_PLAINTEXT_BYTES+52==64*1024*1024,"unchanged limit")
    val data=byteArrayOf(1,2,3,4)
    test(BackupByteLimits.readExact(ByteArrayInputStream(data),4,1,4).contentEquals(data),"exact bound")
    test(rejected { BackupByteLimits.readExact(ByteArrayInputStream(data),3,1,4) },"growing")
    test(rejected { BackupByteLimits.readExact(ByteArrayInputStream(data),5,1,5) },"shrinking")
    test(rejected { BackupByteLimits.readExact(ByteArrayInputStream(data),4,5,6) },"too small")
    var read=false
    val noRead=object:InputStream(){ override fun read():Int { read=true; error("unexpected read") } }
    test(rejected { BackupByteLimits.readExact(noRead,Long.MAX_VALUE,1,4) } && !read,"oversize before read")
    val zeroRead=object:InputStream(){ override fun read()=-1; override fun read(b:ByteArray,off:Int,len:Int)=0 }
    test(rejected { BackupByteLimits.readExact(zeroRead,1,1,4) },"no progress")
    val hashData = ByteArray(150001) { (it % 251).toByte() }
    val hash = SecurityUtils.sha256Hex(hashData)
    var captured: ByteArray? = null
    val shortInput = object : ByteArrayInputStream(hashData) {
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            captured = b
            return super.read(b, off, minOf(len, 1031))
        }
    }
    test(BackupByteLimits.sha256Exact(shortInput, hashData.size.toLong()) == hash, "stream digest matches")
    test(captured?.size == 65536 && captured!!.all { it == 0.toByte() }, "bounded scratch cleared")
    test(rejected { BackupByteLimits.sha256Exact(ByteArrayInputStream(hashData), hashData.size.toLong()-1) }, "digest growing input")
    test(rejected { BackupByteLimits.sha256Exact(ByteArrayInputStream(hashData), hashData.size.toLong()+1) }, "digest shrinking input")
    test(rejected { BackupByteLimits.sha256Exact(zeroRead, 100) }, "digest stalled input")
    read = false
    test(rejected { BackupByteLimits.sha256Exact(noRead, 51) } && !read, "digest small before read")
    test(rejected { BackupByteLimits.sha256Exact(noRead, 64L*1024*1024+1) } && !read, "digest oversize before read")
    val failRead = object : InputStream() {
        override fun read() = -1
        override fun read(b: ByteArray, off: Int, len: Int): Int { captured = b; b[off] = 42; throw java.io.IOException("provider") }
    }
    test(rejected { BackupByteLimits.readExact(failRead, 100, 1, 100) } && captured!!.all { it == 0.toByte() }, "failed read clears result buffer")
    test(rejected { BackupByteLimits.sha256Exact(failRead, 100) } && captured!!.all { it == 0.toByte() }, "failed digest clears scratch buffer")
    val dir=Files.createTempDirectory("backup-bounds").toFile()
    try {
        val file=dir.resolve("archive.altamam").apply { writeBytes(result) }
        test(BackupByteLimits.readFile(file).contentEquals(result),"private file")
        test(BackupByteLimits.sha256File(file)==SecurityUtils.sha256Hex(result), "file digest")
        test(rejected { BackupByteLimits.readFile(file,max=52) },"file max")
        file.writeBytes(data)
        test(rejected { BackupByteLimits.readFile(file) },"file min")
        test(BackupByteLimits.readFile(file,1,4).contentEquals(data),"custom bounds")
        val staged = ByteArray(20001) { (it % 251).toByte() }
        file.writeBytes(staged)
        test(!rejected { BackupByteLimits.verifyWrittenFile(file, staged) },"staged exact across buffers")
        for (offset in listOf(0, 8191, 8192, staged.lastIndex)) {
            file.writeBytes(staged.clone().apply { this[offset] = (this[offset].toInt() xor 1).toByte() })
            test(rejected { BackupByteLimits.verifyWrittenFile(file, staged) },"staged mismatch $offset")
        }
        file.writeBytes(staged.copyOf(staged.size-1))
        test(rejected { BackupByteLimits.verifyWrittenFile(file, staged) },"staged truncated")
        file.writeBytes(staged + byteArrayOf(0))
        test(rejected { BackupByteLimits.verifyWrittenFile(file, staged) },"staged extended")
        file.delete()
        test(rejected { BackupByteLimits.verifyWrittenFile(file, staged) },"staged missing")
    } finally { dir.deleteRecursively() }
    println("Backup format and allocation hardening: $count / $count PASSED; large archive ${largeArchive.size} bytes")
}
