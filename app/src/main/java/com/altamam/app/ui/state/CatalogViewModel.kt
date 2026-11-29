package com.altamam.app.ui.state

import androidx.lifecycle.ViewModel
import com.altamam.app.model.AttendanceStatus
import com.altamam.app.model.Shift
import com.altamam.app.model.StatusHistoryRecord
import com.altamam.app.model.UserAccount
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

internal class StatusEdit(val existing: AttendanceStatus?)
internal class ShiftEdit(val existing: Shift?)
internal class CatalogLoad
internal enum class CatalogAction { SAVE_STATUS, SAVE_SHIFT, ARCHIVE, HISTORY }
internal class CatalogOperation(val action: CatalogAction, val owner: Pair<String, Long>)
internal data class CatalogUiState(
    val statuses: List<AttendanceStatus> = emptyList(),
    val shifts: List<Shift> = emptyList(),
    val loading: Boolean = true,
    val busy: Boolean = false,
    val statusEdit: StatusEdit? = null,
    val shiftEdit: ShiftEdit? = null,
    val historyText: Pair<String, String>? = null
)

/** Main-thread state only. Repository remains authoritative for authorization and writes. */
internal class CatalogViewModel : ViewModel() {
    private val mutableState = MutableStateFlow(CatalogUiState())
    val state: StateFlow<CatalogUiState> = mutableState.asStateFlow()
    private var owner: Pair<String, Long>? = null
    private var load: CatalogLoad? = null
    private var operation: CatalogOperation? = null

    fun openView(user: UserAccount) {
        clearView()
        if (user.isActive) owner = user.sessionOwnerId to user.authVersion
    }
    fun beginLoad(): CatalogLoad? {
        val s = state.value
        if (owner == null || s.busy || s.statusEdit != null || s.shiftEdit != null || s.historyText != null) return null
        mutableState.value = s.copy(loading = true)
        return CatalogLoad().also { load = it }
    }
    fun finishLoad(request: CatalogLoad, result: Result<Pair<List<AttendanceStatus>, List<Shift>>>): Boolean {
        if (owner == null || load !== request) return false
        load = null
        mutableState.value = result.fold({ (statuses, shifts) ->
            state.value.copy(statuses = statuses.toList(), shifts = shifts.toList(), loading = false)
        }, { state.value.copy(statuses = emptyList(), shifts = emptyList(), loading = false) })
        return true
    }
    private fun idle(currentOwner: Pair<String, Long>?): Boolean {
        val s = state.value
        return owner != null && owner == currentOwner && !s.loading && !s.busy &&
            s.statusEdit == null && s.shiftEdit == null && s.historyText == null
    }
    private fun custom(st: AttendanceStatus) = !st.isSystem && !st.isSmartPending && st in state.value.statuses
    fun openStatus(existing: AttendanceStatus?, currentOwner: Pair<String, Long>?): Boolean {
        if (!idle(currentOwner) || (existing != null && (!custom(existing) || existing.isArchived))) return false
        mutableState.value = state.value.copy(statusEdit = StatusEdit(existing)); return true
    }
    fun openShift(existing: Shift?, currentOwner: Pair<String, Long>?): Boolean {
        if (!idle(currentOwner) || (existing != null && (existing.isDefaultUnassigned || existing !in state.value.shifts))) return false
        mutableState.value = state.value.copy(shiftEdit = ShiftEdit(existing)); return true
    }
    fun closeStatus() { if (!state.value.busy) mutableState.value = state.value.copy(statusEdit = null) }
    fun closeShift() { if (!state.value.busy) mutableState.value = state.value.copy(shiftEdit = null) }
    fun closeHistory() { if (!state.value.busy) mutableState.value = state.value.copy(historyText = null) }
    private fun start(action: CatalogAction, currentOwner: Pair<String, Long>?): CatalogOperation? {
        val bound = owner ?: return null
        if (bound != currentOwner || state.value.loading || state.value.busy) return null
        return CatalogOperation(action, bound).also {
            operation = it
            mutableState.value = state.value.copy(busy = true)
        }
    }
    fun beginStatusSave(edit: StatusEdit, currentOwner: Pair<String, Long>?): CatalogOperation? =
        if (state.value.statusEdit === edit) start(CatalogAction.SAVE_STATUS, currentOwner) else null
    fun beginShiftSave(edit: ShiftEdit, currentOwner: Pair<String, Long>?): CatalogOperation? =
        if (state.value.shiftEdit === edit) start(CatalogAction.SAVE_SHIFT, currentOwner) else null
    fun beginArchive(st: AttendanceStatus, currentOwner: Pair<String, Long>?): CatalogOperation? =
        if (idle(currentOwner) && custom(st) && !st.isArchived) start(CatalogAction.ARCHIVE, currentOwner) else null
    fun beginHistory(st: AttendanceStatus, currentOwner: Pair<String, Long>?): CatalogOperation? =
        if (idle(currentOwner) && custom(st)) start(CatalogAction.HISTORY, currentOwner) else null
    private fun pending(token: CatalogOperation) = owner == token.owner && operation === token
    fun finishMutation(token: CatalogOperation, success: Boolean): Boolean {
        if (!pending(token) || token.action == CatalogAction.HISTORY) return false
        operation = null
        val s = state.value
        mutableState.value = s.copy(busy = false, loading = success,
            statusEdit = if (success && token.action == CatalogAction.SAVE_STATUS) null else s.statusEdit,
            shiftEdit = if (success && token.action == CatalogAction.SAVE_SHIFT) null else s.shiftEdit)
        return true
    }
    fun finishHistory(token: CatalogOperation, st: AttendanceStatus, result: Result<List<StatusHistoryRecord>>): Boolean {
        if (!pending(token) || token.action != CatalogAction.HISTORY) return false
        operation = null
        val history = result.getOrNull()?.let { hist ->
            val msg = if (hist.isEmpty()) "لا توجد تعديلات مسجلة بعد."
                else hist.joinToString("\n") { "• ${it.effectiveDate}: ${it.name} (${it.symbol}) — ${it.colorHex}" }
            "تاريخ تعريف الحالة: ${st.name}" to msg
        }
        mutableState.value = state.value.copy(busy = false, historyText = history)
        return true
    }
    fun clearView() {
        owner = null; load = null; operation = null
        mutableState.value = CatalogUiState()
    }
    override fun onCleared() { clearView(); super.onCleared() }
}
