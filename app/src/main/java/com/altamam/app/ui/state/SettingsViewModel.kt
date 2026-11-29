package com.altamam.app.ui.state

import androidx.lifecycle.ViewModel
import com.altamam.app.model.AppSettings
import com.altamam.app.model.UserAccount
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

internal data class SettingsDraft(val theme: String, val timeout: Int, val duration: Int,
    val lead: String, val sound: Boolean, val tone: String) {
    companion object {
        val themes = listOf("SYSTEM", "LIGHT", "DARK")
        val timeouts = listOf(5, 10, 15, 30, 60)
        val durations = listOf(2, 4, 6, 10)
        fun from(settings: AppSettings) = SettingsDraft(
            settings.themeMode.takeIf { it in themes } ?: themes.first(),
            settings.autoLogoutMinutes.takeIf { it in timeouts } ?: timeouts.first(),
            settings.notificationDurationSeconds.takeIf { it in durations } ?: 4,
            settings.notificationLeadMinutes.toString(), settings.notificationSoundEnabled, settings.notificationToneUri)
    }
}
internal class SettingsRequest(val owner: Pair<String, Long>)
internal class SettingsSave(val owner: Pair<String, Long>, val updated: AppSettings)
internal data class SettingsUiState(
    val user: UserAccount? = null,
    val saved: AppSettings = AppSettings(),
    val draft: SettingsDraft = SettingsDraft.from(saved),
    val linkedLabel: String = "",
    val saving: Boolean = false,
    val pickingTone: Boolean = false,
    val passwordOwner: Pair<String, Long>? = null,
    val changingPassword: Boolean = false
) { val busy get() = saving || pickingTone || passwordOwner != null
    val hasUnsavedChanges get() = draft != SettingsDraft.from(saved)
    val leadMinutes get() = if (draft.lead.isBlank()) 0 else draft.lead.trim().toIntOrNull()?.takeIf { it in 0..1440 } }

/** UI-thread state; password strings remain transient in the secure dialog, never in this model. */
internal class SettingsViewModel : ViewModel() {
    private val mutableState = MutableStateFlow(SettingsUiState())
    val state: StateFlow<SettingsUiState> = mutableState.asStateFlow()
    private var linked: SettingsRequest? = null
    private var tone: SettingsRequest? = null
    private var save: SettingsSave? = null
    private var password: SettingsRequest? = null
    private val owner get() = state.value.user?.let { it.sessionOwnerId to it.authVersion }
    fun matches(current: Pair<String, Long>?) = owner != null && owner == current
    fun openView(user: UserAccount?, settings: AppSettings) {
        clearView()
        if (user?.isActive != true) return
        mutableState.value = SettingsUiState(user, settings, SettingsDraft.from(settings),
            if (user.linkedEmployeeId.isNullOrBlank()) "" else "جار تحميل الفرد المرتبط...")
    }
    fun beginLinked(current: Pair<String, Long>?): SettingsRequest? {
        if (!matches(current) || state.value.user?.linkedEmployeeId.isNullOrBlank() || linked != null) return null
        return SettingsRequest(owner!!).also { linked = it }
    }
    fun finishLinked(request: SettingsRequest, current: Pair<String, Long>?, label: String): Boolean {
        if (!matches(current) || linked !== request || request.owner != current) return false
        linked = null
        mutableState.value = state.value.copy(linkedLabel = label)
        return true
    }
    fun edit(current: Pair<String, Long>?, change: (SettingsDraft) -> SettingsDraft) {
        val s = state.value
        if (!matches(current) || s.busy) return
        val next = change(s.draft)
        if (next.theme !in SettingsDraft.themes || next.timeout !in SettingsDraft.timeouts || next.duration !in SettingsDraft.durations) return
        mutableState.value = s.copy(draft = next)
    }
    fun beginTone(current: Pair<String, Long>?): SettingsRequest? {
        if (!matches(current) || state.value.busy) return null
        return SettingsRequest(owner!!).also { tone = it; mutableState.value = state.value.copy(pickingTone = true) }
    }
    fun finishTone(request: SettingsRequest, current: Pair<String, Long>?, value: String?): Boolean {
        if (!matches(current) || tone !== request || request.owner != current) return false
        tone = null
        val s = state.value
        mutableState.value = s.copy(pickingTone = false, draft = if (value == null) s.draft else s.draft.copy(tone = value))
        return true
    }
    fun leadMinutes(): Int? = state.value.leadMinutes
    fun discardDraft(current: Pair<String, Long>?): Boolean {
        val s = state.value
        if (!matches(current) || s.busy || !s.hasUnsavedChanges) return false
        mutableState.value = s.copy(draft = SettingsDraft.from(s.saved))
        return true
    }
    fun beginSave(current: Pair<String, Long>?, pairedFont: String): SettingsSave? {
        val s = state.value
        if (!matches(current) || s.busy) return null
        val leadMinutes = leadMinutes() ?: return null
        val d = s.draft
        val updated = s.saved.copy(arabicFontFamily = pairedFont, themeMode = d.theme,
            autoLogoutMinutes = d.timeout, notificationDurationSeconds = d.duration,
            notificationLeadMinutes = leadMinutes, notificationSoundEnabled = d.sound,
            notificationToneUri = d.tone)
        return SettingsSave(owner!!, updated).also { save = it; mutableState.value = s.copy(saving = true) }
    }
    fun finishSave(request: SettingsSave, current: Pair<String, Long>?, success: Boolean): Boolean {
        if (!matches(current) || save !== request || request.owner != current) return false
        save = null
        val s = state.value
        mutableState.value = s.copy(saving = false, saved = if (success) request.updated else s.saved,
            draft = if (success) SettingsDraft.from(request.updated) else s.draft)
        return true
    }
    fun openPassword(current: Pair<String, Long>?): Boolean {
        if (!matches(current) || state.value.busy) return false
        mutableState.value = state.value.copy(passwordOwner = owner)
        return true
    }
    fun closePassword(dialogOwner: Pair<String, Long>) {
        val s = state.value
        if (!s.changingPassword && s.passwordOwner == dialogOwner) mutableState.value = s.copy(passwordOwner = null)
    }
    fun beginPassword(dialogOwner: Pair<String, Long>, current: Pair<String, Long>?): SettingsRequest? {
        val s = state.value
        if (!matches(current) || s.passwordOwner != dialogOwner || current != dialogOwner || s.changingPassword) return null
        return SettingsRequest(dialogOwner).also { password = it; mutableState.value = s.copy(changingPassword = true) }
    }
    // Success deliberately invalidates the old session, so completion is bound to the original token.
    fun finishPassword(request: SettingsRequest, success: Boolean): Boolean {
        if (password !== request || owner != request.owner) return false
        password = null
        mutableState.value = state.value.copy(changingPassword = false, passwordOwner = if (success) null else request.owner)
        return true
    }
    fun clearView() {
        linked = null; tone = null; save = null; password = null
        mutableState.value = SettingsUiState()
    }
    override fun onCleared() { clearView(); super.onCleared() }
}
