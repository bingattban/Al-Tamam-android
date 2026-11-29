package com.altamam.app.util

/** Pure domain decision rules for E01–E04, independent of Android/SQLite. */
data class RolloverStatusIds(val leave: String, val permission: String, val pending: String)
data class RolloverGrant(val id: String, val type: String, val reason: String?)
data class RolloverPrevious(val statusId: String, val pendingOriginType: String?, val reason: String?,
    val sourceType: String? = null, val grantId: String? = null)
data class RolloverPlan(
    val statusId: String,
    val sourceType: String,
    val grantId: String? = null,
    val pendingOriginType: String? = null,
    val reason: String? = null
)

object DailyRolloverRules {
    /** Approved intervals outrank carry-forward, including an archived custom status.
     * A historical/manual record for the target day is handled by the repository before this call.
     */
    fun decide(
        statusIds: RolloverStatusIds,
        covering: RolloverGrant?,
        endedYesterday: RolloverGrant?,
        previous: RolloverPrevious?
    ): RolloverPlan? {
        if (covering != null) {
            val newStatus = when (covering.type) {
                "leave" -> statusIds.leave
                "permission" -> statusIds.permission
                else -> return null
            }
            return RolloverPlan(newStatus, "grant_auto", covering.id, reason = covering.reason)
        }
        if (endedYesterday != null) {
            val detail = when (endedYesterday.type) {
                "leave" -> "انتهت الإجازة — بانتظار تحديد الحالة"
                "permission" -> "انتهى الإذن — بانتظار تحديد الحالة"
                else -> return null
            }
            return RolloverPlan(statusIds.pending, "smart_pending", pendingOriginType = endedYesterday.type, reason = detail)
        }
        if (previous == null) return null // First service day with no approval is an integrity gap.
        return when (previous.statusId) {
            statusIds.pending -> RolloverPlan(
                statusIds.pending, "smart_pending", pendingOriginType = previous.pendingOriginType,
                reason = previous.reason ?: "بانتظار تحديد الحالة"
            )
            statusIds.leave, statusIds.permission -> {
                // A standalone correction is an explicitly approved day, not a grant or future interval.
                if (previous.grantId == null && previous.sourceType in setOf("correction", "exceptional_correction")) {
                    val origin = if (previous.statusId == statusIds.leave) "leave" else "permission"
                    RolloverPlan(statusIds.pending, "smart_pending", pendingOriginType = origin,
                        reason = if (origin == "leave") "انتهت الإجازة المستدركة — بانتظار تحديد الحالة" else "انتهى الإذن المستدرك — بانتظار تحديد الحالة")
                } else null // An unexplained legacy unlinked record remains an integrity gap.
            }
            else -> RolloverPlan(previous.statusId, "auto_rollover")
        }
    }
}
