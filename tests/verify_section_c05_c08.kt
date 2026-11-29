/** JVM policy checks for C05-C08 (Android-only lifecycle/DB require phone verification). */
import com.altamam.app.security.LocalBootstrapPolicy
import com.altamam.app.security.SessionTimeoutPolicy
import com.altamam.app.security.SecurityUtils
import com.altamam.app.security.SessionManager
import com.altamam.app.model.UserAccount
import com.altamam.app.model.UserRole
import android.content.Context

fun main() {
    var count = 0
    fun ok(value: Boolean, label: String) { check(value) { label }; count++ }
    val t = 15
    val lastWall = 1_700_000_000_000L
    val lastElapsed = 300_000L
    fun remain(wallDelta: Long, elapsedDelta: Long, minutes: Int = t) =
        SessionTimeoutPolicy.remainingMillis(lastWall, lastElapsed, lastWall + wallDelta, lastElapsed + elapsedDelta, minutes)

    ok(remain(0, 0) == 900_000L, "fresh 15min session")
    ok(remain(60_000L, 60_000L) == 840_000L, "one minute elapsed")
    ok(remain(899_999L, 899_999L) == 1L, "last millisecond")
    ok(remain(900_000L, 900_000L) == 0L, "exact timeout")
    ok(remain(900_001L, 900_001L) == 0L, "past timeout")
    ok(remain(600_000L, 100_000L) == 300_000L, "wall-clock forward")
    ok(remain(100_000L, 600_000L) == 300_000L, "monotonic clock forward")
    ok(remain(-1L, 100_000L) == 0L, "wall clock moved backwards")
    ok(SessionTimeoutPolicy.remainingMillis(lastWall, lastElapsed, lastWall, lastElapsed - 1, t) == 0L, "elapsed reboot/wrap fail-closed")
    ok(SessionTimeoutPolicy.remainingMillis(0L, lastElapsed, lastWall, lastElapsed, t) == 0L, "missing activity fail-closed")
    ok(SessionTimeoutPolicy.remainingMillis(lastWall, 0, lastWall + 60_000L, 900_000L, t) == 840_000L, "previous v3 session fallback")
    ok(remain(60_000L, 60_000L, 1) == 0L, "minimum timeout one minute")
    ok(remain(60_000L, 60_000L, 240) == 239 * 60_000L, "maximum timeout")
    ok(remain(60_000L, 60_000L, 241) == 239 * 60_000L, "timeout upper bound")
    ok(remain(60_000L, 60_000L, 0) == 0L, "timeout lower bound")

    ok(LocalBootstrapPolicy.isAllowed(true, "LOCAL_SQLITE"), "debug local bootstrap permitted")
    ok(!LocalBootstrapPolicy.isAllowed(false, "LOCAL_SQLITE"), "release local bootstrap denied")
    ok(!LocalBootstrapPolicy.isAllowed(true, "SUPABASE"), "cloud mode never permits bootstrap")
    ok(!LocalBootstrapPolicy.isAllowed(false, "SUPABASE"), "release cloud bootstrap denied")

    val sm = SessionManager(Context())
    val user = UserAccount("u1", "localuser", "localuser@bingattban.com", "اختبار", UserRole.ADMIN,
        null, true, false, "day", "day", authVersion = 7)
    sm.startSession(user)
    ok(sm.getSavedUserId() == "u1", "session user saved")
    ok(sm.getSavedAuthVersion() == 7L, "session generation saved")
    ok(!sm.isTimedOut(), "new session valid")
    sm.recordVerifiedInteraction(user.copy(id = "different"))
    ok(sm.getSavedUserId() == "u1", "another user cannot update session")
    sm.recordVerifiedInteraction(user.copy(authVersion = 8))
    ok(sm.getSavedAuthVersion() == 7L, "old session generation cannot be changed by UI")
    sm.recordVerifiedInteraction(user)
    ok(sm.millisUntilTimeout() in 1L..900_000L, "verified UI activity refreshes deadline")
    sm.clearSession()
    ok(sm.isTimedOut(), "cleared session timed out")
    ok(sm.getSavedUserId() == null && sm.getSavedAuthVersion() == -1L, "session cleared fully")
    ok(SecurityUtils.validatePassword("abc123") == null, "standard local account password policy")
    println("C05-C08 session/bootstrap policy checks: $count / $count PASSED")
}
