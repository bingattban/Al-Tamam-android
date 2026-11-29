package com.altamam.app.security

import android.content.Context
import android.content.SharedPreferences
import android.os.SystemClock
import android.util.Base64
import com.altamam.app.model.AppSettings
import com.altamam.app.model.UserAccount
import com.altamam.app.model.DomainException
import java.util.UUID
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Locale
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

object SecurityUtils {

    const val SUPABASE_DOMAIN = "@bingattban.com"
    private const val PBKDF2_ITERATIONS = 210000
    private const val KEY_LENGTH_BITS = 256
    internal const val MAX_PASSWORD_LENGTH = 4096
    // Public fixed dummy digest; never used as an account credential.
    internal const val DUMMY_PASSWORD_HASH = "pbkdf2_sha256\$210000\$AAAAAAAAAAAAAAAAAAAAAA==\$AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="

    internal fun needsPasswordUpgrade(storedHash: String): Boolean =
        storedHash.split('$').let { it.size == 4 && it[0] == "pbkdf2_sha256" &&
            (it[1].toIntOrNull() ?: PBKDF2_ITERATIONS) < PBKDF2_ITERATIONS }

    fun toSupabaseInternalEmail(username: String): String {
        val clean = username.trim().lowercase(Locale.ROOT)
        // Cloud adapter receives an email-shaped identifier, never a user-provided suffix.
        return "$clean$SUPABASE_DOMAIN"
    }

    fun validateUsername(username: String): String? {
        val trimmed = username.trim()
        if (trimmed.isEmpty()) return "يرجى إدخال اسم المستخدم"
        // Username stays short (not an email); reject only separators that break
        // the username -> internal email mapping. Other rules are owner-defined.
        if (trimmed.any { it == '@' || it.isWhitespace() || Character.isISOControl(it) }) {
            return "اسم المستخدم لا يجوز أن يحتوي على مسافات أو علامة @ أو رموز تحكم"
        }
        val letterCount = trimmed.count { it in 'a'..'z' || it in 'A'..'Z' }
        if (letterCount < 3) {
            return "اسم المستخدم يجب أن يحتوي على 3 أحرف إنجليزية على الأقل"
        }
        return null
    }

    fun validatePassword(password: String): String? {
        if (password.length > MAX_PASSWORD_LENGTH) return "كلمة المرور تتجاوز الحد المسموح"
        if (password.length < 6) {
            return "كلمة المرور يجب ألا تقل عن 6 خانات"
        }
        if (password.none { it in 'a'..'z' || it in 'A'..'Z' }) {
            return "كلمة المرور يجب أن تحتوي على حرف إنجليزي واحد على الأقل"
        }
        return null
    }

    fun hashPassword(password: String): String {
        require(password.length <= MAX_PASSWORD_LENGTH) { "كلمة المرور تتجاوز الحد المسموح" }
        val salt = ByteArray(16)
        SecureRandom().nextBytes(salt)
        val derived = pbkdf2(password.toCharArray(), salt, PBKDF2_ITERATIONS, KEY_LENGTH_BITS)
        val saltB64 = Base64.encodeToString(salt, Base64.NO_WRAP)
        return try {
            val hashB64 = Base64.encodeToString(derived, Base64.NO_WRAP)
            "pbkdf2_sha256\$$PBKDF2_ITERATIONS\$$saltB64\$$hashB64"
        } finally { derived.fill(0) }
    }

    fun verifyPassword(password: String, storedHash: String): Boolean {
        // Reject malformed/hostile hashes before spending CPU or allocating large buffers.
        return try {
            if (password.length > MAX_PASSWORD_LENGTH || storedHash.length > 256) return false
            val parts = storedHash.split("$")
            if (parts.size != 4 || parts[0] != "pbkdf2_sha256") return false
            val iterations = parts[1].toIntOrNull() ?: return false
            if (iterations !in 10_000..1_000_000) return false
            val salt = Base64.decode(parts[2], Base64.NO_WRAP)
            val expected = Base64.decode(parts[3], Base64.NO_WRAP)
            if (salt.size !in 16..64 || expected.size !in 16..64) return false
            val actual = pbkdf2(password.toCharArray(), salt, iterations, expected.size * 8)
            try { MessageDigest.isEqual(expected, actual) } finally { actual.fill(0); expected.fill(0) }
        } catch (_: IllegalArgumentException) {
            false
        } catch (_: java.security.GeneralSecurityException) {
            false
        }
    }

    private fun pbkdf2(password: CharArray, salt: ByteArray, iterations: Int, keyBits: Int): ByteArray {
        try {
            val spec = PBEKeySpec(password, salt, iterations, keyBits)
            return try {
                SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
            } finally { spec.clearPassword() }
        } finally { password.fill('\u0000') }
    }

    fun sha256Hex(data: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(data)
        return digest.joinToString("") { "%02x".format(it) }
    }

    fun encryptBackup(plainJson: String, passphrase: String): ByteArray {
        require(plainJson.length <= BackupByteLimits.MAX_PLAINTEXT_BYTES) { "حجم النسخة يتجاوز الحد المسموح" }
        val plainBytes = plainJson.toByteArray(Charsets.UTF_8)
        try {
            require(plainBytes.size <= BackupByteLimits.MAX_PLAINTEXT_BYTES) { "حجم النسخة يتجاوز الحد المسموح" }
            val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
            val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
            val keyBytes = pbkdf2(passphrase.toCharArray(), salt, PBKDF2_ITERATIONS, KEY_LENGTH_BITS)
            try {
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(keyBytes, "AES"), GCMParameterSpec(128, iv))
                // Write directly into the final archive; avoid full ciphertext and concatenation copies.
                val archive = ByteArray(plainBytes.size + BackupByteLimits.OVERHEAD)
                "ALTAMAM2".toByteArray(Charsets.US_ASCII).copyInto(archive)
                salt.copyInto(archive, 8)
                iv.copyInto(archive, 24)
                val written = cipher.doFinal(plainBytes, 0, plainBytes.size, archive, 36)
                check(written == plainBytes.size + 16)
                return archive
            } finally { keyBytes.fill(0) }
        } finally { plainBytes.fill(0) }
    }

    fun constantTimeHexEquals(a: String, b: String): Boolean =
        MessageDigest.isEqual(a.toByteArray(Charsets.US_ASCII), b.toByteArray(Charsets.US_ASCII))

    fun decryptBackup(encrypted: ByteArray, passphrase: String): String {
        require(encrypted.size in BackupByteLimits.OVERHEAD..BackupByteLimits.MAX_ARCHIVE_BYTES) {
            "حجم ملف النسخة الاحتياطية غير صالح"
        }
        val header = String(encrypted, 0, 8, Charsets.US_ASCII)
        if (header != "ALTAMAM1" && header != "ALTAMAM2") {
            throw IllegalArgumentException("صيغة ملف النسخة الاحتياطية غير معتمدة")
        }
        val salt = encrypted.copyOfRange(8, 24)
        val iv = encrypted.copyOfRange(24, 36)
        val iterations = if (header == "ALTAMAM1") 20000 else PBKDF2_ITERATIONS
        val keyBytes = pbkdf2(passphrase.toCharArray(), salt, iterations, KEY_LENGTH_BITS)
        try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(keyBytes, "AES"), GCMParameterSpec(128, iv))
            // doFinal authenticates the entire message before any plaintext is returned.
            val plainBytes = cipher.doFinal(encrypted, 36, encrypted.size - 36)
            return try { String(plainBytes, Charsets.UTF_8) } finally { plainBytes.fill(0) }
        } finally { keyBytes.fill(0) }
    }
}

/**
 * Session duration is measured from actual user interaction, never from database reads,
 * rollover jobs, lifecycle callbacks, or background work. Two independent clocks prevent
 * a backwards wall-clock change from silently extending an already-open session.
 * If the device reboots and the monotonic clock resets, fail closed.
 */
object SessionTimeoutPolicy {
    fun remainingMillis(
        lastWallMs: Long,
        lastElapsedMs: Long,
        nowWallMs: Long,
        nowElapsedMs: Long,
        timeoutMinutes: Int
    ): Long {
        if (lastWallMs <= 0L || nowWallMs < lastWallMs) return 0L
        val duration = timeoutMinutes.coerceIn(1, 240).toLong() * 60_000L
        val wallRemaining = duration - (nowWallMs - lastWallMs)
        if (lastElapsedMs <= 0L) return wallRemaining.coerceAtLeast(0L) // v3 session fallback
        if (nowElapsedMs < lastElapsedMs) return 0L
        val elapsedRemaining = duration - (nowElapsedMs - lastElapsedMs)
        return minOf(wallRemaining, elapsedRemaining).coerceAtLeast(0L)
    }
}

/** Only debug-capable, explicitly local installations may initialize test accounts. */
object LocalBootstrapPolicy {
    fun isAllowed(isDebuggable: Boolean, dataSourceMode: String): Boolean =
        isDebuggable && dataSourceMode == "LOCAL_SQLITE"
}

class SessionManager(context: Context, private val preferencesName: String = "altamam_session_prefs") {

    private val prefs: SharedPreferences =
        context.getSharedPreferences(preferencesName, Context.MODE_PRIVATE)

    @Volatile
    var currentUser: UserAccount? = null
        private set

    data class Binding(val userId: String, val authVersion: Long, val sessionId: String) {
        val owner: Pair<String, Long> get() = sessionId to authVersion
    }

    private val expectedOwner = ThreadLocal<Pair<String, Long>>()
    // Process-local fence: a completed logout/restore or newer login invalidates
    // an authentication result that was still being verified off the UI thread.
    private var loginEpoch = Any()

    @Synchronized internal fun captureLoginEpoch(): Any = loginEpoch

    @Synchronized internal fun cancelPendingLoginIfNoSession() {
        if (binding() == null) loginEpoch = Any()
    }

    /** A worker may not silently adopt a replacement session between authorization calls. */
    fun <T> withOwner(owner: Pair<String, Long>, block: () -> T): T {
        val previous = expectedOwner.get()
        if (previous != null && previous != owner) throw DomainException("تغيرت الجلسة؛ أعد فتح الشاشة")
        expectedOwner.set(owner)
        try {
            if (binding()?.owner != owner) throw DomainException("تغيرت الجلسة؛ أعد فتح الشاشة")
            return block()
        } finally {
            if (previous == null) expectedOwner.remove() else expectedOwner.set(previous)
        }
    }

    @Synchronized fun binding(): Binding? {
        val id = getSavedUserId() ?: return null
        val token = prefs.getString(KEY_SESSION_ID, null)?.takeIf { it.isNotBlank() } ?: return null
        // Persisted preferences alone cannot resurrect a session after process death or failed logout.
        if (liveProcessSessions[preferencesName] != token) return null
        val version = getSavedAuthVersion()
        if (id.isBlank() || version < 0L) return null
        return Binding(id, version, token)
    }

    @Synchronized fun authorizedBinding(): Binding? {
        val saved = binding()
        val expected = expectedOwner.get()
        if (expected != null && expected != saved?.owner) throw DomainException("تغيرت الجلسة؛ أعد فتح الشاشة")
        return saved
    }

    @Synchronized fun startSession(user: UserAccount): UserAccount = startSession(user, loginEpoch)

    @Synchronized internal fun startSession(user: UserAccount, expectedEpoch: Any): UserAccount {
        if (expectedEpoch !== loginEpoch) throw DomainException("تغيرت الجلسة أثناء تسجيل الدخول؛ أعد المحاولة")
        val bound = user.copy(sessionId = UUID.randomUUID().toString())
        liveProcessSessions.remove(preferencesName)
        val saved = prefs.edit()
            .putString(KEY_USER_ID, user.id)
            .putLong(KEY_AUTH_VERSION, user.authVersion)
            .putString(KEY_SESSION_ID, bound.sessionId)
            .putLong(KEY_LAST_ACTIVITY, System.currentTimeMillis())
            .putLong(KEY_LAST_INTERACTION_ELAPSED, SystemClock.elapsedRealtime())
            .commit()
        if (!saved) {
            clearSession()
            throw IllegalStateException("تعذر حفظ جلسة الدخول بصورة آمنة")
        }
        liveProcessSessions[preferencesName] = bound.sessionId
        loginEpoch = Any()
        currentUser = bound
        return bound
    }

    @Synchronized fun updateCachedUser(user: UserAccount, expected: Binding): UserAccount? {
        if (binding() != expected || user.id != expected.userId || user.authVersion != expected.authVersion || isTimedOut()) return null
        return user.copy(sessionId = expected.sessionId).also { currentUser = it }
    }

    @Synchronized fun matches(user: UserAccount): Boolean =
        user.sessionId.isNotBlank() && authorizedBinding() == Binding(user.id, user.authVersion, user.sessionId) && !isTimedOut()

    /** Call only after UI interaction AND a fresh repository authorization check. */
    @Synchronized fun recordVerifiedInteraction(user: UserAccount) {
        if (!matches(user)) return
        prefs.edit()
            .putLong(KEY_LAST_ACTIVITY, System.currentTimeMillis())
            .putLong(KEY_LAST_INTERACTION_ELAPSED, SystemClock.elapsedRealtime())
            .apply()
    }

    fun getSavedUserId(): String? = prefs.getString(KEY_USER_ID, null)

    fun getSavedAuthVersion(): Long = prefs.getLong(KEY_AUTH_VERSION, -1L)

    @Synchronized fun millisUntilTimeout(): Long {
        if (binding() == null) return 0L
        // UUID-bound sessions are never legacy v3 sessions. Both clocks are
        // mandatory; a partial preference record must not revive a session.
        val elapsed = prefs.getLong(KEY_LAST_INTERACTION_ELAPSED, 0L)
        if (elapsed <= 0L) return 0L
        return SessionTimeoutPolicy.remainingMillis(
            prefs.getLong(KEY_LAST_ACTIVITY, 0L),
            elapsed,
            System.currentTimeMillis(), SystemClock.elapsedRealtime(),
            getSettings().autoLogoutMinutes
        )
    }

    fun isTimedOut(): Boolean = millisUntilTimeout() <= 0L

    @Synchronized fun clearIfBinding(expected: Binding): Boolean {
        if (binding() != expected) return false
        clearSession()
        return true
    }

    @Synchronized fun clearIfOwner(owner: Pair<String, Long>): Boolean {
        val saved = binding() ?: return false
        if (saved.owner != owner) return false
        return clearIfBinding(saved)
    }

    @Synchronized fun clearSession() {
        // Revoke in memory before attempting disk I/O; even a failed commit cannot authorize.
        liveProcessSessions.remove(preferencesName)
        loginEpoch = Any()
        currentUser = null
        prefs.edit()
            .remove(KEY_USER_ID)
            .remove(KEY_AUTH_VERSION)
            .remove(KEY_SESSION_ID)
            .remove(KEY_LAST_ACTIVITY)
            .remove(KEY_LAST_INTERACTION_ELAPSED)
            .commit()
    }

    fun getSettings(): AppSettings = AppSettings(
        autoLogoutMinutes = prefs.getInt(KEY_TIMEOUT_MIN, 15),
        notificationLeadMinutes = prefs.getInt(KEY_NOTIF_LEAD, 0),
        notificationDurationSeconds = prefs.getInt(KEY_NOTIF_DURATION, 4),
        notificationSoundEnabled = prefs.getBoolean(KEY_NOTIF_SOUND, true),
        notificationToneUri = prefs.getString(KEY_NOTIF_TONE, "") ?: "",
        arabicFontFamily = prefs.getString(KEY_FONT_FAMILY, "PAIRED") ?: "PAIRED",
        themeMode = prefs.getString(KEY_THEME_MODE, "SYSTEM") ?: "SYSTEM"
    )

    @Synchronized fun saveSettingsFor(actor: UserAccount, settings: AppSettings) {
        if (!matches(actor)) throw DomainException("تغيرت الجلسة؛ أعد فتح الإعدادات")
        saveSettings(settings)
    }

    private fun saveSettings(settings: AppSettings) {
        val saved = prefs.edit()
            .putInt(KEY_TIMEOUT_MIN, settings.autoLogoutMinutes.coerceIn(1, 240))
            .putInt(KEY_NOTIF_LEAD, settings.notificationLeadMinutes.coerceIn(0, 1440))
            .putInt(KEY_NOTIF_DURATION, settings.notificationDurationSeconds.coerceIn(2, 15))
            .putBoolean(KEY_NOTIF_SOUND, settings.notificationSoundEnabled)
            .putString(KEY_NOTIF_TONE, settings.notificationToneUri)
            .putString(KEY_FONT_FAMILY, settings.arabicFontFamily)
            .remove(KEY_SUPABASE_URL)
            .remove(KEY_SUPABASE_KEY)
            .remove(KEY_DS_MODE)
            .putString(KEY_THEME_MODE, settings.themeMode)
            .commit()
        if (!saved) throw IllegalStateException("تعذر حفظ الإعدادات على الجهاز")
    }

    // Unread/read state is per authenticated user, never shared across accounts on this phone.
    @Synchronized fun markNotificationRead(notifId: String, actor: UserAccount) {
        if (!matches(actor)) return
        val userId = actor.id
        val key = "$KEY_READ_NOTIFS.$userId"
        val current = prefs.getStringSet(key, emptySet())?.toMutableSet() ?: mutableSetOf()
        current.add(notifId)
        prefs.edit().putStringSet(key, current).apply()
    }

    @Synchronized fun getReadNotificationIds(actor: UserAccount): Set<String> {
        if (!matches(actor)) throw DomainException("تغيرت الجلسة؛ أعد فتح التنبيهات")
        val userId = actor.id
        return prefs.getStringSet("$KEY_READ_NOTIFS.$userId", emptySet()) ?: emptySet()
    }

    companion object {
        // App components share one process. A real process restart always requires a fresh login.
        private val liveProcessSessions = java.util.concurrent.ConcurrentHashMap<String, String>()
        private const val KEY_USER_ID = "active_user_id"
        private const val KEY_AUTH_VERSION = "active_auth_version"
        private const val KEY_SESSION_ID = "active_session_id"
        private const val KEY_LAST_ACTIVITY = "last_activity_ms"
        private const val KEY_LAST_INTERACTION_ELAPSED = "last_interaction_elapsed_ms"
        private const val KEY_TIMEOUT_MIN = "auto_logout_minutes"
        private const val KEY_NOTIF_LEAD = "notif_lead_minutes"
        private const val KEY_NOTIF_DURATION = "notif_duration_sec"
        private const val KEY_NOTIF_SOUND = "notif_sound_enabled"
        private const val KEY_NOTIF_TONE = "notif_tone_uri"
        private const val KEY_FONT_FAMILY = "arabic_font_family"
        private const val KEY_SUPABASE_URL = "supabase_url"
        private const val KEY_SUPABASE_KEY = "supabase_anon_key"
        private const val KEY_DS_MODE = "data_source_mode"
        private const val KEY_THEME_MODE = "theme_mode"
        private const val KEY_READ_NOTIFS = "read_notification_ids"
    }
}
