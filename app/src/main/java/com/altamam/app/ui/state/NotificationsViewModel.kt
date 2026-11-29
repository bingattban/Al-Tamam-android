package com.altamam.app.ui.state

import androidx.lifecycle.ViewModel
import com.altamam.app.model.SmartNotification
import com.altamam.app.util.AlertPresentationPolicy
import com.altamam.app.util.DateUtils
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.time.Instant
import java.time.LocalDate

internal class NotificationLoad(val owner: Pair<String, Long>, val date: LocalDate)
internal data class NotificationsUiState(
    val unread: Int = 0,
    val readFailed: Boolean = false,
    val dialogLoading: Boolean = false,
    val dialog: List<SmartNotification>? = null
) {
    val label: String get() = when {
        readFailed -> "التنبيهات (!)"
        unread > 0 -> "التنبيهات ($unread)"
        else -> "التنبيهات"
    }
}
internal data class NotificationDelivery(val delayMillis: Long, val dueCount: Int = 0,
    val dialogFailed: Boolean = false, val retryNow: Boolean = false)

/** Main-thread state. Android scheduling, authorized reads and notices stay in the activity. */
internal class NotificationsViewModel : ViewModel() {
    private val mutableState = MutableStateFlow(NotificationsUiState())
    val state: StateFlow<NotificationsUiState> = mutableState.asStateFlow()
    private var owner: Pair<String, Long>? = null
    private var foreground = false
    private var pending: NotificationLoad? = null
    private var dialogDate: LocalDate? = null
    private val shownReminderIds = mutableSetOf<String>()

    fun resume(currentOwner: Pair<String, Long>) {
        if (owner != currentOwner) {
            pause()
            shownReminderIds.clear()
            owner = currentOwner
        }
        foreground = true
    }

    fun beginRefresh(date: LocalDate): NotificationLoad? {
        val bound = owner ?: return null
        if (!foreground || pending != null) return null
        if (dialogDate != null && dialogDate != date) {
            mutableState.value = state.value.copy(dialog = null, dialogLoading = true)
            dialogDate = null
        }
        return NotificationLoad(bound, date).also { pending = it }
    }

    /** Returns true if the dialog joined a pending read or needs a new one. */
    fun requestDialog(currentOwner: Pair<String, Long>?): Boolean {
        val s = state.value
        if (!foreground || owner == null || owner != currentOwner || s.dialogLoading || s.dialog != null) return false
        mutableState.value = s.copy(dialogLoading = true)
        return true
    }

    fun finish(request: NotificationLoad, currentOwner: Pair<String, Long>?, result: Result<List<SmartNotification>>,
        lead: Int, now: Instant): NotificationDelivery? {
        if (!foreground || pending !== request || owner != request.owner) return null
        pending = null
        if (currentOwner != request.owner) { clearView(); return null }
        if (request.date != now.atZone(DateUtils.OFFICIAL_ZONE_ID).toLocalDate()) {
            val s = state.value
            if (s.dialog != null) mutableState.value = s.copy(dialog = null, dialogLoading = true)
            dialogDate = null
            return NotificationDelivery(1L, retryNow = true)
        }
        val s = state.value
        return result.fold({ notifications ->
            val snapshot = notifications.filter { !it.isReminderNote }
            shownReminderIds.retainAll(snapshot.map { it.id }.toSet())
            val due = snapshot.filter { it.id !in shownReminderIds && AlertPresentationPolicy.isDue(it, lead, now) }
            shownReminderIds.addAll(due.map { it.id })
            val dialogOpen = s.dialogLoading || s.dialog != null
            dialogDate = if (dialogOpen) request.date else null
            mutableState.value = s.copy(unread = snapshot.count { !it.isRead }, readFailed = false,
                dialogLoading = false, dialog = if (dialogOpen) snapshot else null)
            NotificationDelivery(AlertPresentationPolicy.nextRefreshMillis(snapshot, lead, now, shownReminderIds), due.size)
        }, {
            // Failed reads retain the last verified count; never turn an error into a verified zero.
            dialogDate = null
            mutableState.value = s.copy(readFailed = true, dialogLoading = false, dialog = null)
            NotificationDelivery(60_000L, dialogFailed = s.dialogLoading || s.dialog != null)
        })
    }

    fun closeDialog() { dialogDate = null; mutableState.value = state.value.copy(dialog = null, dialogLoading = false) }

    fun canRead(snapshot: List<SmartNotification>, currentOwner: Pair<String, Long>?, date: LocalDate): Boolean =
        foreground && owner != null && owner == currentOwner && dialogDate == date && state.value.dialog === snapshot

    /** A read started before marking cannot overwrite the refreshed badge. */
    fun afterMarkRead() { closeDialog(); pending = null }

    fun pause() {
        foreground = false
        pending = null
        dialogDate = null
        mutableState.value = NotificationsUiState()
    }

    fun clearView() { pause(); owner = null; shownReminderIds.clear() }
    override fun onCleared() { clearView(); super.onCleared() }
}
