package com.altamam.app.data.local

import android.database.sqlite.SQLiteDatabase
import com.altamam.app.model.*
import com.altamam.app.util.*
import java.time.LocalDate
import java.time.YearMonth

/** Correction validation and preview planning; no writes or transaction ownership. */
internal data class DerivedCorrection(val date: String, val original: DailyAttendance?, val replacement: RolloverPlan)
internal data class CorrectionImpactPlan(
    val preview: CorrectionImpactPreview,
    val derivedChanges: List<DerivedCorrection>
)

/** Ordinary corrections are limited to the approved ten calendar days. */
internal fun validateCorrectionDates(first: LocalDate, last: LocalDate, today: LocalDate) {
    if (!DateUtils.isWithinStandardCorrectionWindow(first, today) ||
        !DateUtils.isWithinStandardCorrectionWindow(last, today)) {
        throw DomainException("لا يسمح بالاستدراك الاعتيادي خارج اليوم الحالي و9 أيام سابقة")
    }
}

internal fun preparedCorrection(
    employeeId: String, startDateStr: String, endDateStr: String,
    newStatusId: String, exceptional: Boolean,
    db: SQLiteDatabase, today: LocalDate, actor: UserAccount, reason: String
): Triple<Employee, AttendanceStatus, List<LocalDate>> {
    if (exceptional && (actor.role != UserRole.SUPER_ADMIN || !actor.isProtectedRoot))
        throw DomainException("الاستدراك الاستثنائي محصور بالإدارة العامة")
    if (exceptional && reason.isBlank()) throw DomainException("سبب الاستدراك الاستثنائي إلزامي")
    if (!DateUtils.isValidIsoDate(startDateStr) || !DateUtils.isValidIsoDate(endDateStr)) {
        throw DomainException("صيغة التاريخ غير صحيحة")
    }
    val first = DateUtils.parseDate(startDateStr)
    val last = DateUtils.parseDate(endDateStr)
    if (last.isBefore(first)) throw DomainException("تاريخ النهاية قبل تاريخ البداية")
    if (last.isAfter(today)) throw DomainException("لا يجوز الاستدراك بتاريخ مستقبلي")
    val emp = getEmployeeByIdInternal(db, employeeId) ?: throw DomainException("الفرد غير موجود")
    val status = getStatusByIdInternal(db, newStatusId) ?: throw DomainException("الحالة غير موجودة")
    if (status.isSmartPending) throw DomainException("لا يمكن استدراك حالة إلى (؟)")
    if (status.isArchived) throw DomainException("لا يمكن اعتماد حالة مؤرشفة")
    if (exceptional) {
        if (DateUtils.getMonthArchiveState(YearMonth.from(first), today) != MonthArchiveState.LOCKED ||
            DateUtils.getMonthArchiveState(YearMonth.from(last), today) != MonthArchiveState.LOCKED)
            throw DomainException("الاستدراك الاستثنائي مخصص للأشهر المغلقة نهائيا فقط")
    } else validateCorrectionDates(first, last, today)
    val dates = DateUtils.datesBetweenInclusive(first, last)
    if (membershipPeriods(db, emp.id).none { it.contains(startDateStr) && it.contains(endDateStr) })
        throw DomainException("الاستدراك يجب أن يكون ضمن فترة عضوية واحدة")
    for (day in dates) {
        val d = DateUtils.formatDate(day)
        if (!isMemberOn(db, emp.id, d)) {
            throw DomainException("اليوم $d خارج فترة خدمة الفرد؛ لم تنفذ أي تعديلات")
        }
        // An approved grant's frozen interval and beneficiary history are not revoked by
        // a status correction. Grant cancellation requires a separately approved workflow.
        if (actor.role == UserRole.SUPERVISOR && getDailyRecordInternal(db, emp.id, d)?.statusId == AlTamamDbHelper.STATUS_LEAVE_ID)
            throw DomainException("لا يحق للمشرف تعديل إجازة معتمدة")
        if (findGrantCovering(db, emp.id, d) != null) {
            throw DomainException("اليوم $d مشمول بإجازة أو إذن معتمد؛ لا يمكن استبداله بالاستدراك دون معالجة المنحة الأصلية")
        }
    }
    return Triple(emp, status, dates)
}

internal fun correctionImpactPlan(
    db: SQLiteDatabase, actor: UserAccount, emp: Employee, status: AttendanceStatus,
    days: List<LocalDate>, today: LocalDate, reason: String, exceptional: Boolean
): CorrectionImpactPlan {
    // Fingerprint exact selected rows and the downstream automatic chain so that an
    // intervening edit invalidates an already confirmed preview.
    val fingerprint = CorrectionFingerprint()
    fingerprint.add("correction-v2", actor.id, actor.authVersion.toString(), actor.sessionId,
        emp.id, emp.version.toString(), status.id, status.codeKey, status.name, status.symbol,
        status.colorHex, status.textColorHex, status.isSystem.toString(), status.isSmartPending.toString(),
        status.isArchived.toString(), status.sortOrder.toString(), reason, exceptional.toString(), today.toString())
    fun addRecord(kind: String, date: String, row: DailyAttendance?) {
        fingerprint.add(kind, date, row?.id, row?.version?.toString(), row?.statusId,
            row?.sourceType, row?.grantId, row?.grantScopeType, row?.pendingOriginType,
            row?.reason, row?.approvedByUserId, row?.approvedByName, row?.approvedAt)
    }
    for (day in days) {
        val d = DateUtils.formatDate(day)
        addRecord("selected", d, getDailyRecordInternal(db, emp.id, d))
    }
    val changes = mutableListOf<DerivedCorrection>()
    val statusIds = RolloverStatusIds(
        AlTamamDbHelper.STATUS_LEAVE_ID,
        AlTamamDbHelper.STATUS_PERMISSION_ID,
        AlTamamDbHelper.STATUS_PENDING_ID
    )
    val correctionPeriod = membershipPeriods(db, emp.id).firstOrNull { it.contains(days.last().toString()) }
        ?: throw DomainException("تاريخ الاستدراك خارج العضوية")
    fingerprint.add("membership", correctionPeriod.startDate, correctionPeriod.endDate)
    var prev = RolloverPrevious(status.id, null, null, if (exceptional) "exceptional_correction" else "correction", null)
    var day = days.last().plusDays(1)
    var protectedBoundary: String? = null
    while (!day.isAfter(today)) {
        val d = DateUtils.formatDate(day)
        if (!correctionPeriod.contains(d)) break
        val covering = findGrantCovering(db, emp.id, d)
        val endedYesterday = findApprovedGrantEndingOn(db, emp.id, DateUtils.formatDate(day.minusDays(1)))
        val existing = getDailyRecordInternal(db, emp.id, d)
        addRecord("later", d, existing)
        fingerprint.add("grants", covering?.id, covering?.grantType, covering?.reason,
            endedYesterday?.id, endedYesterday?.type, endedYesterday?.reason)
        val record = existing?.let {
            CorrectionRecordedDay(it.statusId, it.sourceType, it.grantId, it.pendingOriginType, it.reason)
        }
        if (covering != null || !AttendanceCorrectionRules.canRecalculate(record)) {
            protectedBoundary = d
            break // A manually approved state or approved grant is an immutable new anchor.
        }
        val plan = DailyRolloverRules.decide(statusIds, null, endedYesterday, prev)
        if (plan == null || plan.grantId != null) {
            protectedBoundary = d
            break // Cannot infer a status: preserve actual facts rather than guessing.
        }
        if (AttendanceCorrectionRules.differs(record, plan)) {
            changes.add(DerivedCorrection(d, existing, plan))
        }
        prev = RolloverPrevious(plan.statusId, plan.pendingOriginType, plan.reason, plan.sourceType, plan.grantId)
        day = day.plusDays(1)
    }
    val signature = fingerprint.finish()
    return CorrectionImpactPlan(
        CorrectionImpactPreview(
            selectedDays = days.size,
            changedDerivedDays = changes.count { it.original != null },
            filledMissingDays = changes.count { it.original == null },
            firstAffectedDate = changes.firstOrNull()?.date,
            lastAffectedDate = changes.lastOrNull()?.date,
            protectedNextDate = protectedBoundary,
            signature = signature
        ),
        changes
    )
}
