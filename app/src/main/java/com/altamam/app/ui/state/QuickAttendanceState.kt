package com.altamam.app.ui.state

import com.altamam.app.model.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal class QuickPreviewRequest(val input: QuickAttendanceInput)
internal class QuickCommitRequest(val preview: QuickAttendancePreview)
internal data class QuickAttendanceUiState(
    val opened: Boolean = false,
    val closed: Boolean = false,
    val input: QuickAttendanceInput = QuickAttendanceInput(""),
    val preview: QuickAttendancePreview? = null,
    val busy: Boolean = false,
    val error: String = "",
    val confirmation: QuickAttendancePreview? = null,
    val grantRequest: Pair<QuickAttendancePreview, QuickAttendanceRow>? = null
)

/** Dialog-scoped, main-thread state. The repository remains the authority for preview and atomic commit. */
internal class QuickAttendanceState {
    private val mutable = MutableStateFlow(QuickAttendanceUiState())
    val state = mutable.asStateFlow()
    private var reading: QuickPreviewRequest? = null
    private var writing: QuickCommitRequest? = null
    private fun editable(s: QuickAttendanceUiState) = s.opened && !s.closed && !s.busy && s.confirmation == null && s.grantRequest == null

    fun show() { if (!mutable.value.closed) mutable.value = mutable.value.copy(opened = true) }
    fun close(): Boolean {
        if (mutable.value.closed) return false
        reading = null
        writing = null
        mutable.value = QuickAttendanceUiState(closed = true)
        return true
    }
    fun editText(text: String) {
        val s = mutable.value
        if (editable(s)) mutable.value = s.copy(input = QuickAttendanceInput(text), preview = null, error = "")
    }
    fun beginPreview(next: QuickAttendanceInput): QuickPreviewRequest? {
        val s = mutable.value
        if (!editable(s) || next.text != s.input.text || next.text.isBlank()) return null
        val request = QuickPreviewRequest(next)
        reading = request
        mutable.value = s.copy(input = next, preview = null, error = "", busy = true)
        return request
    }
    fun finishPreview(request: QuickPreviewRequest, result: Result<QuickAttendancePreview>) {
        if (reading !== request || mutable.value.closed) return
        reading = null
        val s = mutable.value
        val p = result.getOrNull()
        mutable.value = if (p != null && p.input == request.input) s.copy(preview = p, busy = false)
            else s.copy(busy = false, preview = null, error = result.exceptionOrNull()?.let {
                UserFacingErrors.message(it, "تعذر فحص النص؛ تحقق من التاريخ والتنسيق")
            } ?: "تعذر فحص النص؛ أعد الفحص")
    }
    fun requestGrant(p: QuickAttendancePreview, row: QuickAttendanceRow) {
        val s = mutable.value
        if (editable(s) && s.preview === p && row in p.rows && !row.excluded && row.grantRequired && row.selected != null)
            mutable.value = s.copy(grantRequest = p to row)
    }
    fun cancelGrant() { mutable.value = mutable.value.copy(grantRequest = null) }
    fun applyGrant(p: QuickAttendancePreview, row: QuickAttendanceRow, value: QuickGrantInput): QuickPreviewRequest? {
        val s = mutable.value
        if (s.grantRequest != (p to row) || s.preview !== p || value.reason.isBlank()) return null
        cancelGrant()
        return beginPreview(s.input.copy(grants = s.input.grants + (row.entry.line to value)))
    }
    fun confirm() {
        val s = mutable.value
        val p = s.preview ?: return
        if (editable(s) && p.input == s.input && p.canCommit) mutable.value = s.copy(confirmation = p)
    }
    fun cancelConfirmation() { mutable.value = mutable.value.copy(confirmation = null) }
    fun beginCommit(p: QuickAttendancePreview): QuickCommitRequest? {
        val s = mutable.value
        if (!s.opened || s.closed || s.busy || s.confirmation !== p || s.preview !== p || s.input != p.input || !p.canCommit) return null
        val request = QuickCommitRequest(p)
        writing = request
        mutable.value = s.copy(confirmation = null, busy = true)
        return request
    }
    /** Only a current, confirmed request may deliver success. On failure a fresh preview is required. */
    fun finishCommit(request: QuickCommitRequest, result: Result<Int>): Int? {
        if (writing !== request || mutable.value.closed) return null
        writing = null
        val s = mutable.value
        mutable.value = s.copy(preview = null, busy = false, error = result.exceptionOrNull()?.let {
            UserFacingErrors.message(it, "لم يتم الاعتماد؛ أعد الفحص")
        }.orEmpty())
        return result.getOrNull()
    }
}
