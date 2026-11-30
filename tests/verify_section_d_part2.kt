/** D05–D10 local JVM cryptography regression. This is NOT an Android instrumentation test. */
import com.altamam.app.security.SecurityUtils
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

private fun legacyArchive(message: String, pass: String): ByteArray {
    val salt = ByteArray(16) { (it + 5).toByte() }
    val iv = ByteArray(12) { (it + 33).toByte() }
    val spec = PBEKeySpec(pass.toCharArray(), salt, 20000, 256)
    val derived = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
    spec.clearPassword()
    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
    cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(derived, "AES"), GCMParameterSpec(128, iv))
    return "ALTAMAM1".toByteArray(Charsets.US_ASCII) + salt + iv + cipher.doFinal(message.toByteArray())
}

fun main() {
    var count = 0
    fun test(yes: Boolean, label: String) { check(yes) { label }; count++ }
    fun fails(block: () -> Unit): Boolean = try { block(); false } catch (_: Exception) { true }
    val pass = "aSecureOfflinePhrase123"
    val payload = "{\"app\":\"Al-Tamam\",\"sample\":\"حضور تجريبي\"}"
    val encrypted = SecurityUtils.encryptBackup(payload, pass)
    test(encrypted.copyOfRange(0, 8).toString(Charsets.US_ASCII) == "ALTAMAM2", "new KDF header")
    test(SecurityUtils.decryptBackup(encrypted, pass) == payload, "new archive round trip")
    test(fails { SecurityUtils.decryptBackup(encrypted, "wrongPassphrase") }, "wrong pass rejected")
    val tampered = encrypted.copyOf()
    tampered[tampered.lastIndex] = (tampered.last().toInt() xor 1).toByte()
    test(fails { SecurityUtils.decryptBackup(tampered, pass) }, "AES-GCM tampering rejected")
    test(fails { SecurityUtils.decryptBackup(encrypted.copyOfRange(0, 25), pass) }, "truncated archive rejected")
    test(encrypted.contentEquals(SecurityUtils.encryptBackup(payload, pass)).not(), "new random salt and nonce")
    val old = legacyArchive(payload, pass)
    test(SecurityUtils.decryptBackup(old, pass) == payload, "backwards compatible ALTAMAM1")
    test(fails { SecurityUtils.decryptBackup(old, "bad-passphrase") }, "legacy wrong password rejected")
    test(SecurityUtils.constantTimeHexEquals("aa0123", "aa0123"), "checksum match")
    test(!SecurityUtils.constantTimeHexEquals("aa0123", "aa0124"), "checksum mismatch")
    println("D05-D10 AES-GCM archive format tests: $count / $count PASSED")
}
