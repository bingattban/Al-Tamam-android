package com.altamam.app.ui.state

import androidx.lifecycle.ViewModel
import com.altamam.app.model.DomainException
import com.altamam.app.model.HomeEmployeeRow
import com.altamam.app.model.HomeSummaryCard
import com.altamam.app.model.UserAccount
import com.altamam.app.model.UserFacingErrors
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.time.LocalDate
import java.util.concurrent.Future

internal data class Snapshot(
    val cards: List<HomeSummaryCard>, val rows: List<HomeEmployeeRow>,
    val date: LocalDate, val owner: String, val revision: Long
)
internal data class SelectedList(val snapshot: Snapshot, val title: String, val showStatusCol: Boolean, val rows: List<HomeEmployeeRow>)
internal data class HomeUiState(val snapshot: Snapshot? = null, val selectedList: SelectedList? = null, val error: String? = null)

/** All public actions and delivery callbacks run on the main thread. Reads run on the existing bounded executor. */
internal class HomeViewModel(
    private val today: () -> LocalDate,
    private val sessionOwner: () -> Pair<String, Long>?,
    private val requireActiveSession: () -> UserAccount,
    private val readHome: (String) -> Pair<List<HomeSummaryCard>, List<HomeEmployeeRow>>,
    private val submitRead: (Runnable) -> Future<*>,
    private val postMain: (Runnable) -> Unit
) : ViewModel() {
    private val mutableState = MutableStateFlow(HomeUiState())
    val state: StateFlow<HomeUiState> = mutableState.asStateFlow()
    private var generation = 0L
    private var pendingTask: Future<*>? = null

    fun refresh() {
        val requestedDate = today()
        val expectedOwner = sessionOwner()
        // Always reload authoritative attendance when returning to the tab.
        mutableState.value = HomeUiState()
        val request = ++generation
        pendingTask?.cancel(false)
        pendingTask = submitRead(Runnable {
            val result = runCatching {
                val user = requireActiveSession()
                if (expectedOwner == null || expectedOwner != (user.sessionOwnerId to user.authVersion)) {
                    throw DomainException("تغيرت الجلسة؛ أعد فتح الرئيسية")
                }
                val data = readHome(requestedDate.toString())
                Snapshot(data.first, data.second, requestedDate, user.sessionOwnerId, user.authVersion)
            }
            postMain(Runnable delivery@{
                if (request != generation) return@delivery
                if (today() != requestedDate) { refresh(); return@delivery }
                result.onSuccess { data ->
                    val current = runCatching { requireActiveSession() }.getOrNull()
                    mutableState.value = if (current != null && current.sessionOwnerId == data.owner && current.authVersion == data.revision) {
                        HomeUiState(snapshot = data)
                    } else HomeUiState(error = "انتهت الجلسة؛ يرجى تسجيل الدخول")
                }.onFailure { e -> mutableState.value = HomeUiState(error = UserFacingErrors.message(e, "تعذر تحميل بيانات الرئيسية")) }
            })
        })
    }

    fun selectCard(data: Snapshot, card: HomeSummaryCard) {
        if (mutableState.value.snapshot !== data) return
        val allRows = data.rows
        val filtered = if (card.key == "total") allRows else allRows.filter { it.status?.id == card.key }
        mutableState.value = mutableState.value.copy(selectedList = SelectedList(data, card.title, card.key == "total", filtered))
    }

    fun dismissSelection() {
        mutableState.value = mutableState.value.copy(selectedList = null)
    }

    /** Drop employee data and invalidate queued callbacks whenever the view is destroyed. */
    fun clearView() {
        generation++
        pendingTask?.cancel(false)
        pendingTask = null
        mutableState.value = HomeUiState()
    }

    override fun onCleared() {
        clearView()
        super.onCleared()
    }
}
