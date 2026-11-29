package com.altamam.app.ui.state

import androidx.lifecycle.ViewModel
import com.altamam.app.model.ImportPreviewResult
import com.altamam.app.model.UserAccount
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

internal enum class ImportPhase { IDLE, PICKING, READING, CONFIRMING, COMMITTING }
internal class ImportReadRequest(val owner: Pair<String, Long>)
internal class ImportConfirmation(val preview: ImportPreviewResult, val owner: Pair<String, Long>)
internal data class ExcelImportUiState(
    val preview: ImportPreviewResult? = null,
    val phase: ImportPhase = ImportPhase.IDLE
) {
    val busy: Boolean get() = phase != ImportPhase.IDLE
}

/** Main-thread presentation state. The repository owns authorization and transactional import. */
internal class ExcelImportViewModel : ViewModel() {
    private val mutableState = MutableStateFlow(ExcelImportUiState())
    val state: StateFlow<ExcelImportUiState> = mutableState.asStateFlow()
    private var owner: Pair<String, Long>? = null
    private var reading: ImportReadRequest? = null
    private var confirmation: ImportConfirmation? = null

    fun openView(user: UserAccount) {
        clearView()
        if (user.isActive) owner = user.sessionOwnerId to user.authVersion
    }

    private fun owns(currentOwner: Pair<String, Long>?) = owner != null && owner == currentOwner

    fun beginPicker(currentOwner: Pair<String, Long>?): Boolean {
        if (!owns(currentOwner) || state.value.busy) return false
        mutableState.value = state.value.copy(phase = ImportPhase.PICKING)
        return true
    }

    fun cancelPicker() {
        if (state.value.phase == ImportPhase.PICKING) mutableState.value = state.value.copy(phase = ImportPhase.IDLE)
    }

    fun beginRead(currentOwner: Pair<String, Long>?): ImportReadRequest? {
        val bound = owner ?: return null
        if (!owns(currentOwner) || state.value.phase != ImportPhase.PICKING) return null
        return ImportReadRequest(bound).also {
            reading = it
            mutableState.value = ExcelImportUiState(phase = ImportPhase.READING)
        }
    }

    fun finishRead(request: ImportReadRequest, result: Result<ImportPreviewResult>): Boolean {
        if (owner != request.owner || reading !== request || state.value.phase != ImportPhase.READING) return false
        reading = null
        val preview = result.getOrNull()?.takeIf { it.previewOwnerKey == request.owner.first && it.previewAuthVersion == request.owner.second }
        // Copy the collections so the preview used for confirmation is independent of the loader.
        mutableState.value = ExcelImportUiState(preview?.copy(
            validNewRows = preview.validNewRows.toList(), rejectedRows = preview.rejectedRows.toList(),
            unknownShiftRows = preview.unknownShiftRows.toList(), warningRows = preview.warningRows.toList()
        ))
        return true
    }

    fun beginConfirmation(currentOwner: Pair<String, Long>?): ImportConfirmation? {
        val bound = owner ?: return null
        val preview = state.value.preview ?: return null
        if (!owns(currentOwner) || state.value.busy || preview.validNewRows.isEmpty()) return null
        return ImportConfirmation(preview, bound).also {
            confirmation = it
            mutableState.value = state.value.copy(phase = ImportPhase.CONFIRMING)
        }
    }

    fun cancelConfirmation(request: ImportConfirmation) {
        if (confirmation !== request || state.value.phase != ImportPhase.CONFIRMING) return
        confirmation = null
        mutableState.value = state.value.copy(phase = ImportPhase.IDLE)
    }

    fun beginCommit(request: ImportConfirmation, currentOwner: Pair<String, Long>?): Boolean {
        if (!owns(currentOwner) || owner != request.owner || confirmation !== request ||
            state.value.phase != ImportPhase.CONFIRMING || state.value.preview !== request.preview) return false
        mutableState.value = state.value.copy(phase = ImportPhase.COMMITTING)
        return true
    }

    fun finishCommit(request: ImportConfirmation, success: Boolean): Boolean {
        if (owner != request.owner || confirmation !== request || state.value.phase != ImportPhase.COMMITTING) return false
        confirmation = null
        mutableState.value = ExcelImportUiState(preview = if (success) null else state.value.preview)
        return true
    }

    fun clearView() {
        owner = null
        reading = null
        confirmation = null
        mutableState.value = ExcelImportUiState()
    }

    override fun onCleared() { clearView(); super.onCleared() }
}
