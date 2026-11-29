import android.content.Context
import android.content.MockPreferences
import android.content.SharedPreferences
import com.altamam.app.model.*
import com.altamam.app.security.SecurityUtils
import com.altamam.app.security.SessionManager
import java.util.UUID

fun main() {
    var count = 0
    fun test(name: String, block: () -> Unit) { block(); count++; println("PASS $name") }
    val backing = MockPreferences()
    var failWrites = false
    val prefs = object : SharedPreferences by backing {
        override fun edit(): SharedPreferences.Editor {
            if (!failWrites) return backing.edit()
            // Simulate storage that retains all previous session keys after a failed commit.
            val discard = MockPreferences().edit()
            return object : SharedPreferences.Editor by discard {
                override fun commit() = false
                override fun remove(key: String): SharedPreferences.Editor = this
                override fun putString(key: String, value: String?): SharedPreferences.Editor = this
                override fun putLong(key: String, value: Long): SharedPreferences.Editor = this
            }
        }
    }
    val context = object : Context() { override fun getSharedPreferences(name: String, mode: Int) = prefs }
    val name = "session_process_security_test"
    val manager = SessionManager(context, name)
    val user = UserAccount("a", "admin", "", "Admin", UserRole.ADMIN, null, true, false, "", "", 7L)
    test("persisted token alone cannot authorize") {
        backing.edit().putString("active_user_id", user.id).putLong("active_auth_version", 7L)
            .putString("active_session_id", UUID.randomUUID().toString()).commit()
        check(manager.binding() == null && manager.isTimedOut())
    }
    val live = manager.startSession(user)
    test("same-process manager reconstruction preserves live session") {
        check(SessionManager(context, name).matches(live))
    }
    test("failed logout persistence cannot resurrect session") {
        failWrites = true
        manager.clearSession()
        check(backing.getString("active_session_id", null) == live.sessionId)
        check(manager.binding() == null && !manager.matches(live))
        check(SessionManager(context, name).binding() == null)
    }
    test("failed login persistence cannot publish session") {
        check(runCatching { manager.startSession(user) }.isFailure)
        check(manager.binding() == null && manager.currentUser == null)
    }
    test("fresh login works after storage recovery") {
        failWrites = false
        val next = manager.startSession(user)
        check(manager.matches(next) && !manager.matches(live))
        manager.clearSession()
    }
    test("password length bounds at validation and KDF entry points") {
        val max = "a".repeat(SecurityUtils.MAX_PASSWORD_LENGTH)
        val over = max + "a"
        check(SecurityUtils.validatePassword(max) == null)
        check(SecurityUtils.validatePassword(over) != null)
        check(runCatching { SecurityUtils.hashPassword(over) }.isFailure)
        val digest = SecurityUtils.hashPassword("abc123")
        check(!SecurityUtils.verifyPassword(over, digest))
        check(SecurityUtils.verifyPassword("abc123", digest))
    }
    println("$count process session/password scenarios passed")
}
