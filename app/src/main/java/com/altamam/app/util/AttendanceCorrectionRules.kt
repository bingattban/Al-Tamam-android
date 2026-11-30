package com.altamam.app.util

/** E05: only rows created by automatic inference may be re-derived after a correction.
 * Manual approvals, prior corrections and frozen approved grants are immutable anchors.
 */
data class CorrectionRecordedDay(
    val statusId: String,
    val sourceType: String,
    val grantId: String?,
    val pendingOriginType: String?,
    val reason: String?
)

object AttendanceCorrectionRules {
    private val RECOMPUTABLE_SOURCES = setOf("auto_rollover", "smart_pending")

    fun canRecalculate(record: CorrectionRecordedDay?): Boolean =
        record == null || (record.grantId == null && record.sourceType in RECOMPUTABLE_SOURCES)

    fun differs(record: CorrectionRecordedDay?, plan: RolloverPlan): Boolean =
        record == null || record.statusId != plan.statusId ||
            record.sourceType != plan.sourceType || record.grantId != plan.grantId ||
            record.pendingOriginType != plan.pendingOriginType || record.reason != plan.reason
}

/** Unambiguous, ordered preview fingerprint: null, empty and delimiter-containing
 * fields are distinct. Only ephemeral confirmation tokens use this format. */
internal class CorrectionFingerprint {
    private val digest = java.security.MessageDigest.getInstance("SHA-256")
    fun add(vararg fields: String?) {
        for (field in fields) {
            val bytes = field?.toByteArray(Charsets.UTF_8)
            digest.update(java.nio.ByteBuffer.allocate(4).putInt(bytes?.size ?: -1).array())
            if (bytes != null) digest.update(bytes)
        }
    }
    fun finish(): String = digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
}
