/** JVM-only local auth checks, using Android API shims in tests/kotlin_stubs. */
import com.altamam.app.security.SecurityUtils
import com.altamam.app.security.SessionManager
import com.altamam.app.model.UserAccount
import com.altamam.app.model.UserRole
import android.content.Context

fun main() {
    var checks = 0
    fun verify(condition: Boolean, message: String) { check(condition) { message }; checks++ }
    verify(SecurityUtils.validateUsername("ahmed") == null, "valid username")
    verify(SecurityUtils.validateUsername("A12bd") == null, "three English letters")
    verify(SecurityUtils.validateUsername("ab1") != null, "insufficient letters")
    verify(SecurityUtils.validateUsername("أحمد") != null, "English letters required")
    verify(SecurityUtils.validateUsername("ahmed@example.com") != null, "short username only")
    verify(SecurityUtils.validatePassword("a12345") == null, "valid password")
    verify(SecurityUtils.validatePassword("123456") != null, "missing English letter")
    verify(SecurityUtils.validatePassword("abc12") != null, "too short")
    verify(SecurityUtils.toSupabaseInternalEmail(" Ahmed ") == "ahmed@bingattban.com", "internal ID")
    val raw = "Example1!-local"
    val hashed = SecurityUtils.hashPassword(raw)
    verify(!hashed.contains(raw), "password must not be stored as plaintext")
    verify(SecurityUtils.verifyPassword(raw,hashed), "correct password verification")
    verify(!SecurityUtils.verifyPassword("incorrect",hashed), "incorrect password rejected")
    verify(SecurityUtils.hashPassword(raw) != hashed, "fresh per-password salt")
    verify(!SecurityUtils.verifyPassword(raw,"malformed"), "malformed hashes rejected")
    verify(!SecurityUtils.verifyPassword(raw,"pbkdf2_sha256${'$'}99999999${'$'}bad${'$'}bad"), "unsafe iteration rejected")
    val prefs = SessionManager(Context())
    val user = UserAccount("id","user","user@bingattban.com","اسم","role".let { UserRole.ADMIN },null,true,false,"today","today",authVersion=5)
    prefs.startSession(user)
    verify(prefs.getSavedAuthVersion()==5L, "session generation persisted")
    prefs.clearSession()
    verify(prefs.getSavedAuthVersion()==-1L, "session generation cleared")
    verify(prefs.getSavedUserId()==null, "user identity cleared")
    println("C security/KDF/session JVM checks: $checks / $checks PASSED")
}
