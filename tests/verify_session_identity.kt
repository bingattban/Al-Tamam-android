import android.content.Context
import android.content.MockPreferences
import android.content.SharedPreferences
import com.altamam.app.model.*
import com.altamam.app.security.SessionManager
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/** Executable host tests of actual SessionManager; Android persistence/lifecycle still require instrumentation. */
fun main() {
    val prefs = MockPreferences()
    val context = object : Context() {
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences = prefs
    }
    val sm = SessionManager(context)
    val account = UserAccount("a", "admin", "", "Admin", UserRole.ADMIN, null, true, false, "", "", 7L)
    var count = 0
    fun checkCase(name: String, block: () -> Unit) { block(); count++; println("PASS $name") }
    fun key(u: UserAccount) = u.sessionOwnerId to u.authVersion
    val a = sm.startSession(account)
    val bindingA = sm.binding()!!
    checkCase("fresh random UUID independent of account/version") {
        check(UUID.fromString(a.sessionId).version() == 4 && a.id == account.id && a.authVersion == 7L)
        check(sm.matches(a) && !sm.matches(account) && sm.currentUser == a)
    }
    val restored = SessionManager(context)
    checkCase("manager reconstruction in the same process binds the original token") {
        check(restored.binding() == bindingA && restored.currentUser == null)
        check(restored.updateCachedUser(account, bindingA) == a)
    }
    val b = sm.startSession(account)
    checkCase("same account and auth version relogin rotates token") { check(key(a) != key(b) && !sm.matches(a) && sm.matches(b)) }
    checkCase("late cache update cannot replace new user") { check(sm.updateCachedUser(account, bindingA) == null && sm.currentUser == b) }
    checkCase("stale conditional invalidation cannot clear new session") { check(!sm.clearIfBinding(bindingA) && !sm.clearIfOwner(key(a)) && sm.matches(b)) }
    checkCase("stale queued operation rejected before body") {
        var entered = false
        check(runCatching { sm.withOwner(key(a)) { entered = true } }.isFailure && !entered)
    }
    checkCase("nested operation cannot switch owner") {
        sm.withOwner(key(b)) { check(runCatching { sm.withOwner(key(a)) {} }.isFailure); check(sm.authorizedBinding()?.owner == key(b)) }
    }
    checkCase("exception clears worker binding") {
        check(runCatching { sm.withOwner(key(b)) { error("test") } }.isFailure)
        check(sm.authorizedBinding()?.owner == key(b))
    }
    checkCase("concurrent relogin rejects late repository authorization") {
        val started = CountDownLatch(1); val resume = CountDownLatch(1); val rejected = AtomicBoolean(false)
        val worker = thread {
            runCatching { sm.withOwner(key(b)) { started.countDown(); check(resume.await(5, TimeUnit.SECONDS)); sm.authorizedBinding() } }
                .onFailure { rejected.set(true) }
        }
        check(started.await(5, TimeUnit.SECONDS)); val c = sm.startSession(account); resume.countDown(); worker.join(5000)
        check(!worker.isAlive && rejected.get() && sm.matches(c))
    }
    val c = sm.currentUser!!
    checkCase("stale interaction cannot extend inactivity deadline") {
        prefs.edit().putLong("last_activity_ms", System.currentTimeMillis() - 60_000).commit()
        val before = prefs.getLong("last_activity_ms", 0L)
        sm.recordVerifiedInteraction(b); check(prefs.getLong("last_activity_ms", 0L) == before)
        sm.recordVerifiedInteraction(c); check(prefs.getLong("last_activity_ms", 0L) > before)
    }
    checkCase("stale settings write refused; current write succeeds") {
        val settings = sm.getSettings().copy(autoLogoutMinutes = 30)
        check(runCatching { sm.saveSettingsFor(b, settings) }.isFailure && sm.getSettings().autoLogoutMinutes != 30)
        sm.saveSettingsFor(c, settings); check(sm.getSettings().autoLogoutMinutes == 30)
    }
    checkCase("stale notification write refused; read history stays per account") {
        sm.markNotificationRead("old", b); sm.markNotificationRead("new", c)
        check(sm.getReadNotificationIds(c) == setOf("new"))
        check(runCatching { sm.getReadNotificationIds(b) }.isFailure)
        val d = sm.startSession(account.copy(id = "other")); check(sm.getReadNotificationIds(d).isEmpty())
        val e = sm.startSession(account); check(sm.getReadNotificationIds(e) == setOf("new"))
    }
    checkCase("auth version cannot be substituted") { check(!sm.matches(sm.currentUser!!.copy(authVersion = 8L))) }
    checkCase("logout removes token and rejects former actor") { val last = sm.currentUser!!; check(sm.clearIfOwner(key(last))); check(sm.binding() == null && sm.currentUser == null && !sm.matches(last) && sm.isTimedOut()) }
    checkCase("legacy persisted session without token requires login") {
        prefs.edit().putString("active_user_id", "a").putLong("active_auth_version", 7).putLong("last_activity_ms", System.currentTimeMillis()).commit()
        check(sm.binding() == null && sm.isTimedOut())
    }
    println("$count SessionIdentity scenarios passed")
}
