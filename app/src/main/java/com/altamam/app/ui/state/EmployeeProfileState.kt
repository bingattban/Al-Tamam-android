package com.altamam.app.ui.state

import com.altamam.app.model.EmployeeProfileData
import com.altamam.app.model.UserFacingErrors
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal class ProfileRequest(val employeeId: String)
internal class ProfilePeriodRequest(val employeeId: String, val from: String, val to: String)
internal data class EmployeeProfileUiState(
    val profile: EmployeeProfileData? = null,
    val error: String? = null,
    val from: String = "",
    val to: String = "",
    val periodLines: List<String> = emptyList(),
    val periodLoading: Boolean = false,
    val periodError: Boolean = false
)

/** Owned by the dialog view; all calls run on the UI thread. IO remains session-bound in the host. */
internal class EmployeeProfileState {
    private val mutable = MutableStateFlow(EmployeeProfileUiState())
    val state = mutable.asStateFlow()
    private var profileRequest: ProfileRequest? = null
    private var periodRequest: ProfilePeriodRequest? = null
    private var employeeId: String? = null

    fun open(id: String, from: String, to: String): ProfileRequest {
        close()
        employeeId = id
        mutable.value = EmployeeProfileUiState(from = from, to = to)
        return ProfileRequest(id).also { profileRequest = it }
    }

    fun finishProfile(request: ProfileRequest, result: Result<EmployeeProfileData>): ProfilePeriodRequest? {
        if (profileRequest !== request || employeeId != request.employeeId) return null
        profileRequest = null
        val profile = result.getOrNull()
        if (profile == null || profile.employee.id != request.employeeId) {
            mutable.value = mutable.value.copy(error = result.exceptionOrNull()?.let {
                UserFacingErrors.message(it, "تعذر تحميل ملف الموظف")
            } ?: "تعذر تحميل ملف الموظف")
            return null
        }
        mutable.value = mutable.value.copy(profile = profile)
        return beginPeriod()
    }

    fun changePeriod(from: String, to: String): ProfilePeriodRequest? {
        val s = mutable.value
        if (s.profile == null || employeeId == null || (s.from == from && s.to == to)) return null
        mutable.value = s.copy(from = from, to = to, periodLoading = false, periodError = false, periodLines = listOf(
            if (from > to) "تاريخ البداية يجب ألا يتجاوز النهاية" else "جار تحميل تقرير الفترة..."))
        return beginPeriod()
    }

    fun retryPeriod(): ProfilePeriodRequest? {
        if (!mutable.value.periodError) return null
        return beginPeriod()
    }

    private fun beginPeriod(): ProfilePeriodRequest? {
        val id = employeeId ?: return null
        val s = mutable.value
        if (s.from > s.to) {
            mutable.value = s.copy(periodLoading = false, periodError = false, periodLines = listOf("تاريخ البداية يجب ألا يتجاوز النهاية"))
            return null
        }
        if (s.profile == null) return null
        mutable.value = s.copy(periodLoading = true, periodError = false, periodLines = listOf("جار تحميل تقرير الفترة..."))
        if (periodRequest != null) return null
        return ProfilePeriodRequest(id, s.from, s.to).also { periodRequest = it }
    }

    /** Keep at most one outstanding query; only deliver a result for the current range. */
    fun finishPeriod(request: ProfilePeriodRequest, result: Result<List<String>>): ProfilePeriodRequest? {
        if (periodRequest !== request || employeeId != request.employeeId) return null
        periodRequest = null
        val s = mutable.value
        if (s.from != request.from || s.to != request.to) return beginPeriod()
        mutable.value = s.copy(periodLoading = false, periodError = result.isFailure, periodLines = result.getOrElse {
            listOf(UserFacingErrors.message(it, "تعذر تحميل تقرير الفترة"))
        }.toList())
        return null
    }

    fun close() {
        employeeId = null
        profileRequest = null
        periodRequest = null
        mutable.value = EmployeeProfileUiState()
    }
}
