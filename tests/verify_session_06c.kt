import android.content.Context
import android.content.MockPreferences
import android.content.SharedPreferences
import com.altamam.app.model.*
import com.altamam.app.security.SessionManager
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

fun main() {
    val prefs = MockPreferences()
    val context = object : Context() {
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences = prefs
    }
    val sm = SessionManager(context)
    val account = UserAccount("a", "admin", "", "Admin", UserRole.ADMIN, null, true, false, "", "", 7L)
    var count = 0
    fun test(name: String, block: () -> Unit) { block(); count++; println("PASS $name") }
    fun rejected(block: () -> Unit) { check(runCatching(block).exceptionOrNull() is DomainException) }
    test("logout invalidates an in-flight login even without a current session") {
        val ticket = sm.captureLoginEpoch()
        sm.cancelPendingLoginIfNoSession()
        rejected { sm.startSession(account, ticket) }
        check(sm.binding() == null)
    }
    test("only one completion may publish from the same epoch") {
        val first = sm.captureLoginEpoch(); val second = sm.captureLoginEpoch()
        val live = sm.startSession(account, second)
        rejected { sm.startSession(account, first) }
        check(sm.matches(live))
    }
    test("clear after restore invalidates an in-flight authentication") {
        val ticket = sm.captureLoginEpoch()
        sm.clearSession()
        rejected { sm.startSession(account, ticket) }
        check(sm.binding() == null)
    }
    test("conditional logout of a stale owner does not invalidate a newer login") {
        val old = sm.startSession(account)
        val live = sm.startSession(account)
        val ticket = sm.captureLoginEpoch()
        check(!sm.clearIfOwner(old.sessionOwnerId to old.authVersion))
        check(sm.matches(live))
        sm.startSession(account, ticket)
    }
    test("scoped worker after logout cannot adopt an empty session") {
        val live = sm.startSession(account)
        sm.withOwner(live.sessionOwnerId to live.authVersion) {
            sm.clearSession()
            rejected { sm.authorizedBinding() }
        }
        check(sm.authorizedBinding() == null)
    }
    test("late authentication on another thread cannot revive cleared session") {
        val ready = CountDownLatch(1); val release = CountDownLatch(1)
        var error: Throwable? = null
        val worker = thread {
            val ticket = sm.captureLoginEpoch()
            ready.countDown()
            if (release.await(5, TimeUnit.SECONDS)) error = runCatching { sm.startSession(account, ticket) }.exceptionOrNull()
        }
        check(ready.await(5, TimeUnit.SECONDS)); sm.clearSession(); release.countDown(); worker.join(5000)
        check(!worker.isAlive && error is DomainException && sm.binding() == null)
    }
    test("missing monotonic clock in a UUID session fails closed after recreation") {
        val live = sm.startSession(account)
        prefs.edit().remove("last_interaction_elapsed_ms").commit()
        check(sm.isTimedOut() && !sm.matches(live))
        val recreated = SessionManager(context)
        check(recreated.isTimedOut() && recreated.updateCachedUser(account, recreated.binding()!!) == null)
    }
    test("negative monotonic timestamp also fails closed") {
        sm.startSession(account)
        prefs.edit().putLong("last_interaction_elapsed_ms", -1).commit()
        check(sm.isTimedOut())
    }
    test("a complete new session still survives manager recreation") {
        val live = sm.startSession(account)
        val recreated = SessionManager(context)
        check(recreated.updateCachedUser(account, recreated.binding()!!) == live && recreated.matches(live))
    }
    println("$count Phase06C session scenarios passed")
}
