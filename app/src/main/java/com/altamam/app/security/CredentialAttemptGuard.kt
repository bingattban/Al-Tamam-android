package com.altamam.app.security

import android.content.Context
import android.content.SharedPreferences
import android.os.SystemClock
import com.altamam.app.model.DomainException

/** One bounded, installation-wide budget for password authentication (not backup passphrases).
 * No passwords or account names are stored. Never hold this monitor across database operations.
 */
internal class CredentialAttemptGuard(
    private val prefs: SharedPreferences,
    private val wallClock: () -> Long = System::currentTimeMillis,
    private val elapsedClock: () -> Long = SystemClock::elapsedRealtime,
    private val verifyDigest: (String, String) -> Boolean = SecurityUtils::verifyPassword
) {
    constructor(context: Context) : this(context.getSharedPreferences("credential_attempts_v1", Context.MODE_PRIVATE))

    private var failures = prefs.getInt("failures", 0).coerceIn(0, 9)
    private var lastWall = prefs.getLong("last_wall", 0)
    private var lastElapsed = prefs.getLong("last_elapsed", 0)

    private fun delayMillis(): Long = when (failures) {
        in 0..4 -> 0
        5 -> 30_000
        6 -> 60_000
        7 -> 120_000
        8 -> 240_000
        else -> 300_000
    }

    private fun persist() {
        if (!prefs.edit().putInt("failures", failures).putLong("last_wall", lastWall)
                .putLong("last_elapsed", lastElapsed).commit()) {
            throw DomainException("تعذر حفظ حالة حماية المصادقة؛ أعد المحاولة")
        }
    }

    private fun ageMillis(wall: Long, elapsed: Long): Long {
        if (elapsed >= lastElapsed) return elapsed - lastElapsed
        // A detected reboot rebases onto the new monotonic clock. A backward wall
        // adjustment can require a fresh cooldown, but cannot freeze it indefinitely.
        val age = (wall - lastWall).coerceIn(0, 900_000)
        lastElapsed = elapsed - age
        lastWall = wall - age
        persist()
        return age
    }

    @Synchronized
    fun verify(password: String, storedHash: String?, eligible: Boolean = true): Boolean {
        val nowWall = wallClock()
        val nowElapsed = elapsedClock()
        val age = ageMillis(nowWall, nowElapsed)
        if (age >= 900_000) failures = 0
        val remaining = delayMillis() - age
        if (remaining > 0) {
            throw DomainException("محاولات كثيرة؛ أعد المحاولة بعد ${(remaining + 999) / 1000} ثانية")
        }
        // Reserve the attempt durably before evaluating any credential. A process
        // death or failed KDF must not turn an attempted guess into a free guess.
        failures = (failures + 1).coerceAtMost(9)
        lastWall = nowWall
        lastElapsed = nowElapsed
        persist()
        // Always run a KDF for unknown accounts; a dummy hash can never authorize.
        val verified = verifyDigest(password, storedHash ?: SecurityUtils.DUMMY_PASSWORD_HASH)
        val match = storedHash != null && verified && eligible
        // Preserve the full cooldown from completion, rather than KDF start.
        lastWall = wallClock()
        lastElapsed = elapsedClock()
        val reservedFailures = failures
        if (match) failures = 0
        try {
            persist()
        } catch (e: Exception) {
            // A failed reset must not authorize or clear the in-process budget.
            failures = reservedFailures
            throw e
        }
        return match
    }
}
