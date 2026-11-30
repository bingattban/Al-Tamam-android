import android.content.MockPreferences
import android.content.SharedPreferences
import com.altamam.app.model.DomainException
import com.altamam.app.security.CredentialAttemptGuard
import com.altamam.app.security.SecurityUtils
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec
import java.util.Base64

fun main() {
    var checks = 0
    fun verify(value: Boolean, name: String) { check(value) { name }; checks++ }
    val prefs = MockPreferences()
    var wall = 1_000_000L
    var elapsed = 1_000_000L
    fun guard() = CredentialAttemptGuard(prefs, { wall }, { elapsed })
    fun advance(ms: Long) { wall += ms; elapsed += ms }
    fun blocked(action: () -> Boolean): Boolean = try { action(); false } catch (e: DomainException) { e.message.orEmpty().contains("ثانية") }
    val pass = "Example1!"
    val hash = SecurityUtils.hashPassword(pass)
    var g = guard()
    verify(g.verify(pass, hash), "valid")
    repeat(4) { check(!g.verify("wrong", hash)) }
    verify(!g.verify(pass, null), "unknown account counts as fifth failure")
    verify(blocked { g.verify(pass, hash) }, "shared budget blocks even correct password")
    g = guard()
    verify(blocked { g.verify(pass, hash) }, "persisted across recreation")
    wall += 100_000_000
    verify(blocked { g.verify(pass, hash) }, "wall clock forward does not bypass within boot")
    wall -= 100_000_000
    advance(29_999)
    verify(blocked { g.verify(pass, hash) }, "not before deadline")
    advance(1)
    verify(!g.verify(pass, hash, false), "disabled valid password still counts as failure")
    advance(30_000)
    verify(blocked { g.verify(pass, hash) }, "second delay 60s")
    advance(30_000)
    verify(!g.verify("wrong", hash), "third delay begins")
    advance(60_000)
    verify(blocked { g.verify(pass, hash) }, "third delay 120s")
    advance(60_000)
    verify(g.verify(pass, hash), "success after cooldown")
    verify(prefs.getInt("failures", -1) == 0, "success resets counter")
    repeat(5) { check(!g.verify("wrong", hash)) }
    elapsed = 1L
    g = guard()
    verify(blocked { g.verify(pass, hash) }, "reboot fallback retains cooldown")
    advance(30_000)
    verify(g.verify(pass, hash), "reboot fallback permits recovery")
    repeat(5) { check(!g.verify("wrong", hash)) }
    advance(900_000)
    verify(!g.verify("wrong", hash) && prefs.getInt("failures", -1) == 1, "quiet period resets escalation")
    verify(!g.verify(pass, null), "dummy digest never authorizes")
    val rollback = MockPreferences()
    var rebootGuard = CredentialAttemptGuard(rollback, { wall }, { elapsed })
    repeat(5) { check(!rebootGuard.verify("wrong", hash)) }
    elapsed = 0L
    wall -= 86_400_000L
    rebootGuard = CredentialAttemptGuard(rollback, { wall }, { elapsed })
    verify(blocked { rebootGuard.verify(pass, hash) }, "rollback on reboot cannot bypass cooldown")
    elapsed += 30_000L
    verify(rebootGuard.verify(pass, hash), "rollback on reboot cannot cause indefinite lock")
    val maximum = CredentialAttemptGuard(MockPreferences(), { wall }, { elapsed })
    repeat(5) { check(!maximum.verify("wrong", hash)) }
    for (delay in listOf(30_000L, 60_000L, 120_000L, 240_000L, 300_000L)) {
        advance(delay); check(!maximum.verify("wrong", hash))
    }
    advance(299_999)
    verify(blocked { maximum.verify(pass, hash) }, "cap still enforced")
    advance(1)
    verify(maximum.verify(pass, hash), "cap never exceeds five minutes")
    val salt = ByteArray(16) { it.toByte() }
    val spec = PBEKeySpec(pass.toCharArray(), salt, 10_000, 256)
    val digest = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
    val enc = Base64.getEncoder()
    val legacy = "pbkdf2_sha256\$10000\$${enc.encodeToString(salt)}\$${enc.encodeToString(digest)}"
    verify(SecurityUtils.verifyPassword(pass, legacy), "legacy credentials remain valid")
    verify(SecurityUtils.needsPasswordUpgrade(legacy), "legacy digest selected for upgrade")
    verify(!SecurityUtils.needsPasswordUpgrade(hash), "current digest not upgraded")
    verify(!SecurityUtils.needsPasswordUpgrade(hash.replace("210000", "600000")), "never downgrade stronger digest")
    verify(!SecurityUtils.verifyPassword(pass, "x".repeat(10000)), "oversized hash rejected")
    val concurrent = CredentialAttemptGuard(MockPreferences(), { wall }, { elapsed })
    val start = CountDownLatch(1)
    val failures = AtomicInteger(); val blockedCount = AtomicInteger()
    val threads = List(8) { Thread { start.await(); if (blocked { concurrent.verify("wrong", hash) }) blockedCount.incrementAndGet() else failures.incrementAndGet() } }
    threads.forEach { it.start() }; start.countDown(); threads.forEach { it.join() }
    verify(failures.get() == 5 && blockedCount.get() == 3, "parallel guesses cannot cross threshold")
    // Simulate process loss during KDF: the persisted reservation survives reconstruction.
    val interruptedPrefs = MockPreferences()
    val interrupted = CredentialAttemptGuard(interruptedPrefs, { wall }, { elapsed }) { _, _ ->
        check(interruptedPrefs.getInt("failures", 0) > 0)
        throw IllegalStateException("simulated interruption")
    }
    repeat(5) {
        try { interrupted.verify(pass, hash); error("expected interruption") }
        catch (e: IllegalStateException) { check(e.message == "simulated interruption") }
    }
    verify(interruptedPrefs.getInt("failures", 0) == 5, "interrupted attempts persisted before KDF")
    val restarted = CredentialAttemptGuard(interruptedPrefs, { wall }, { elapsed })
    verify(blocked { restarted.verify(pass, hash) }, "restart cannot bypass reserved attempts")
    advance(30_000)
    verify(restarted.verify(pass, hash), "valid credential resets reserved budget after cooldown")

    // A failed preference commit must prevent a KDF from running and must not authorize.
    val storage = MockPreferences()
    var commits = 0
    var failCommit = 1
    val unreliable = object : SharedPreferences by storage {
        override fun edit(): SharedPreferences.Editor {
            val editor = storage.edit()
            return object : SharedPreferences.Editor by editor {
                override fun putInt(key: String, value: Int): SharedPreferences.Editor { editor.putInt(key, value); return this }
                override fun putLong(key: String, value: Long): SharedPreferences.Editor { editor.putLong(key, value); return this }
                override fun commit(): Boolean = ++commits != failCommit && editor.commit()
            }
        }
    }
    var calls = 0
    val unreliableGuard = CredentialAttemptGuard(unreliable, { wall }, { elapsed }) { _, _ -> calls++; true }
    fun storageRejected(): Boolean = try { unreliableGuard.verify(pass, hash); false }
        catch (e: DomainException) { e.message.orEmpty().contains("حفظ") }
    verify(storageRejected() && calls == 0, "failed reservation blocks verification")
    failCommit = 3 // reserve succeeds, reset fails
    verify(storageRejected() && calls == 1, "failed reset cannot authorize")
    failCommit = -1
    verify(unreliableGuard.verify(pass, hash) && calls == 2, "storage recovery permits normal login")
    println("Credential guard: $checks/$checks PASSED")
}
