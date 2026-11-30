package com.altamam.app.ui

import com.altamam.app.model.UserFacingErrors
import com.altamam.app.model.DomainException
import androidx.compose.runtime.*
import com.altamam.app.ui.compose.TamamMessageDialog
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.view.WindowManager
import com.altamam.app.util.LifecycleTaskQueue
import com.altamam.app.util.LatestResultGate
import androidx.appcompat.app.AppCompatActivity
import com.altamam.app.AlTamamApp
import com.altamam.app.data.AlTamamRepositoryContract
import com.altamam.app.model.UserAccount
import com.altamam.app.util.UiHelper

/**
 * Base activity enforcing mandatory authentication, RTL Arabic layout direction,
 * bundled Arabic typography (Cairo / Tajawal), inactivity auto-logout,
 * and live session/account re-validation on every resume.
 */
abstract class BaseAuthActivity : AppCompatActivity() {

    protected val app: AlTamamApp get() = AlTamamApp.instance
    protected val repo: AlTamamRepositoryContract get() = app.repository

    protected var activeUser: UserAccount? = null
        private set

    private var boundOwner: Pair<String, Long>? = null

    private class MessageRequest(val title: String, val message: String, val positive: String,
        val negative: String?, val owner: Pair<String, Long>, val confirm: () -> Unit, val cancel: () -> Unit)
    private var messageRequest by mutableStateOf<MessageRequest?>(null)

    protected fun showMessage(title: String, message: String, positive: String = "إغلاق",
        negative: String? = null, onCancel: () -> Unit = {}, onConfirm: () -> Unit = {}) {
        if (isFinishing || isDestroyed || !verifySessionOrRedirect()) { onCancel(); return }
        val user = activeUser ?: run { onCancel(); return }
        messageRequest?.cancel?.invoke()
        messageRequest = MessageRequest(title, message, positive, negative, user.sessionOwnerId to user.authVersion, onConfirm, onCancel)
    }

    @Composable
    protected fun MessageDialogs() {
        val request = messageRequest ?: return
        TamamMessageDialog(request.title, request.message, request.positive, request.negative,
            onDismiss = {
                if (messageRequest === request) { messageRequest = null; request.cancel() }
            }, onConfirm = {
                if (messageRequest === request) {
                    messageRequest = null
                    if (verifySessionOrRedirect() && activeUser?.let { it.sessionOwnerId to it.authVersion } == request.owner) request.confirm()
                    else request.cancel()
                }
            })
    }

    private val worker = LifecycleTaskQueue()
    private val latestResults = LatestResultGate()

    internal fun <T> runAuthorizedTask(task: () -> T, latestKey: String? = null, onResult: (Result<T>) -> Unit) {
        if (isFinishing || isDestroyed) return
        val expected = activeUser ?: return
        val delivery = latestKey?.let { latestResults.issue(it) ?: return }
        val action: () -> Unit = {
            val result = runCatching { app.sessionManager.withOwner(expected.sessionOwnerId to expected.authVersion) {
                val current = repo.requireActiveSession()
                if (current.sessionOwnerId != expected.sessionOwnerId || current.authVersion != expected.authVersion) throw DomainException("تغيرت الجلسة؛ أعد فتح الشاشة")
                screenAccessError(current)?.let { throw DomainException(it) }
                task()
            } }
            runOnUiThread {
                if (delivery != null && !latestResults.take(delivery)) return@runOnUiThread
                if (isFinishing || isDestroyed || !verifySessionOrRedirect()) return@runOnUiThread
                val current = activeUser ?: return@runOnUiThread
                if (current.sessionOwnerId == expected.sessionOwnerId && current.authVersion == expected.authVersion) onResult(result)
            }
        }
        var accepted = false
        try {
            accepted = if (latestKey == null) worker.submit(action) else worker.submitLatest(latestKey, action)
        } finally {
            // A failed admission must not leave a delivery ticket behind or clear a newer ticket.
            if (!accepted && delivery != null) latestResults.take(delivery)
        }
    }

    /** Discard waiting reads and suppress late results without interrupting admitted work. */
    protected fun cancelAuthorizedRead(key: String) {
        latestResults.cancel(key)
        worker.cancelLatest(key)
    }

    private val expiryCheck = Runnable {
        if (!isFinishing && !isDestroyed && verifySessionOrRedirect()) {
            scheduleSessionExpiryCheck()
        }
    }

    private var reminderForeground = false
    private var reminderGeneration = 0L
    private var reminderDialog: androidx.appcompat.app.AlertDialog? = null
    private val reminderPoll = Runnable { pollReminderPopup() }

    private fun scheduleReminderPoll(delay: Long = 15_000L) {
        window.decorView.removeCallbacks(reminderPoll)
        if (reminderForeground && !isFinishing && !isDestroyed) window.decorView.postDelayed(reminderPoll, delay)
    }

    private fun pollReminderPopup() {
        if (!reminderForeground || reminderDialog != null || isFinishing || isDestroyed) return
        val generation = reminderGeneration
        runAuthorizedTask({ repo.nextReminderPopup() }, latestKey = "reminder-popup") { result ->
            if (!reminderForeground || generation != reminderGeneration || reminderDialog != null) return@runAuthorizedTask
            val note = result.getOrNull()
            if (note == null || !com.altamam.app.util.AlertPresentationPolicy.canPresentReminder(note, java.time.Instant.now())) {
                scheduleReminderPoll()
                return@runAuthorizedTask
            }
            val dialog = androidx.appcompat.app.AlertDialog.Builder(this)
                .setTitle(note.title).setMessage(note.message)
                .setCancelable(false)
                .setPositiveButton("إغلاق (${note.reminderShownCount + 1}/${note.reminderRepeatCount})") { _, _ ->
                    reminderDialog = null
                    if (!reminderForeground || generation != reminderGeneration || !verifySessionOrRedirect()) return@setPositiveButton
                    runAuthorizedTask({ repo.acknowledgeReminderPopup(note.id, note.reminderShownCount) }) { ack ->
                        if (reminderForeground && generation == reminderGeneration) {
                            if (ack.isFailure) UiHelper.showNotice(this, "تعذر تسجيل ظهور الملاحظة؛ ستتم إعادة المحاولة")
                            scheduleReminderPoll(1_000L)
                        }
                    }
                }.create()
            reminderDialog = dialog
            dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            dialog.show()
            dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            UiHelper.playNotificationSound(this)
        }
    }

    private fun stopReminderPopups() {
        reminderForeground = false
        reminderGeneration++
        cancelAuthorizedRead("reminder-popup")
        window.decorView.removeCallbacks(reminderPoll)
        reminderDialog?.dismiss()
        reminderDialog = null
    }

    /** Individual screens may impose stricter authorization than successful login. */
    protected open fun screenAccessError(user: UserAccount): String? = null

    private fun scheduleSessionExpiryCheck() {
        window.decorView.removeCallbacks(expiryCheck)
        val remaining = app.sessionManager.millisUntilTimeout()
        // Schedule even if the user does not touch the device; the next resume also checks.
        val delay = if (activeUser?.role == com.altamam.app.model.UserRole.SUPERVISOR) minOf(remaining + 1L, 60_000L) else remaining + 1L
        window.decorView.postDelayed(expiryCheck, delay)
    }

    /** Called after changing the configured inactivity period. */
    fun refreshInactivitySchedule() {
        if (verifySessionOrRedirect()) scheduleSessionExpiryCheck()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        window.decorView.layoutDirection = View.LAYOUT_DIRECTION_RTL
        if (!verifySessionOrRedirect()) return
    }

    override fun onResume() {
        super.onResume()
        if (verifySessionOrRedirect()) {
            // Date change while the app was stopped/backgrounded: catch up off the UI thread.
            app.requestRolloverCatchUp()
            scheduleSessionExpiryCheck()
            reminderForeground = true
            scheduleReminderPoll(1L)
        }
    }

    override fun onPause() {
        stopReminderPopups()
        window.decorView.removeCallbacks(expiryCheck)
        super.onPause()
    }

    override fun onDestroy() {
        stopReminderPopups()
        messageRequest = null
        activeUser = null
        latestResults.close()
        worker.close()
        window.decorView.removeCallbacks(expiryCheck)
        super.onDestroy()
    }

    override fun onUserInteraction() {
        super.onUserInteraction()
        if (!isFinishing && !isDestroyed && verifySessionOrRedirect()) {
            // Only genuine interaction advances the inactivity deadline.
            activeUser?.let { app.sessionManager.recordVerifiedInteraction(it) }
            scheduleSessionExpiryCheck()
        }
    }

    protected fun verifySessionOrRedirect(): Boolean {
        return try {
            val pinned = boundOwner
            val current = if (pinned == null) repo.requireActiveSession() else app.sessionManager.withOwner(pinned) { repo.requireActiveSession() }
            val owner = current.sessionOwnerId to current.authVersion
            if (boundOwner != null && boundOwner != owner) throw DomainException("تغيرت الجلسة؛ أعد تسجيل الدخول")
            screenAccessError(current)?.let { throw DomainException(it) }
            boundOwner = owner
            activeUser = current
            true
        } catch (e: Exception) {
            redirectToLogin(UserFacingErrors.message(e, "يرجى تسجيل الدخول"))
            false
        }
    }

    fun redirectAfterPasswordChange() {
        redirectToLogin(null)
    }

    protected fun redirectToLogin(reason: String? = null) {
        stopReminderPopups()
        latestResults.close()
        worker.close()
        window.decorView.removeCallbacks(expiryCheck)
        messageRequest = null
        activeUser = null
        val owner = boundOwner
        val live = app.sessionManager.binding()
        // An obsolete Activity must not clear a newer login or replace its task.
        if (live != null && (owner == null || live.owner != owner)) {
            finish()
            return
        }
        if (owner != null) app.sessionManager.clearIfOwner(owner)
        if (app.sessionManager.binding() != null) { finish(); return }
        app.tabStateStore.clear()
        if (!reason.isNullOrBlank()) {
            UiHelper.showNotice(this, reason)
        }
        val intent = Intent(this, LoginActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
        }
        startActivity(intent)
        finish()
    }
}
