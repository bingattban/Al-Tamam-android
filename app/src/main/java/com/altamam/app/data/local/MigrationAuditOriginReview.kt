package com.altamam.app.data.local

import java.time.OffsetDateTime
import java.time.Duration
import java.time.LocalDate
import java.util.Collections

/** Conservative matching against the actual V8 audit formats. A candidate is NOT a
 * cloud receipt: local audit text is not an immutable structured foreign key. */
internal object MigrationAuditOriginReview {
    class Rejected : IllegalStateException("Migration audit origin review rejected")
    enum class Finding { CANDIDATE, MISSING, AMBIGUOUS, INCONSISTENT, BATCH_ONLY }
    class Entry internal constructor(val attendanceId: String, val finding: Finding, val auditId: Long?) {
        override fun toString() = "AuditOriginEntry(finding=$finding,redacted)"
    }
    class Member internal constructor(val grantId: String, val employeeId: String, val finding: Finding,
                                      val candidateAuditId: Long?) {
        override fun toString() = "GrantMemberOrigin(finding=$finding,redacted)"
    }
    class Report internal constructor(val attendance: List<Entry>, val members: List<Member>) {
        val readyForWrite: Boolean get() = false
        override fun toString() = "AuditOriginReport(attendance=${attendance.size},members=${members.size},readyForWrite=false)"
    }
    private data class Period(val start: LocalDate, val end: LocalDate?) {
        fun contains(day: LocalDate) = day >= start && (end == null || day <= end)
        fun overlaps(start: LocalDate, end: LocalDate) = this.start <= end && (this.end == null || this.end >= start)
    }
    private data class Key(val action: String, val actor: String?, val target: String, val after: String)
    private data class Audit(val id: Long, val transaction: String?, val time: String?, val before: String?)
    private data class Summary(val transaction: String, val actor: String, val before: String)
    private fun MigrationSourceSnapshot.Row.str(name: String) = fields.getValue(name) as String
    private fun MigrationSourceSnapshot.Row.opt(name: String) = fields.getValue(name) as String?
    private fun timestamp(value: String?) = value?.let { runCatching { OffsetDateTime.parse(it.replace(' ', 'T')).toInstant() }.getOrNull() }
    // Bound time proximity conservatively; long-running or legacy unzoned events remain unresolved.
    private fun near(approved: String?, audit: String?): Boolean {
        val first = timestamp(approved) ?: return false
        val second = timestamp(audit) ?: return false
        return Duration.between(first, second) in Duration.ZERO..Duration.ofMinutes(10)
    }
    fun inspect(approved: MigrationIntegratedReview.Approved, snapshot: MigrationSourceSnapshot.Snapshot,
                checkpoint: () -> Unit): Report = try {
        MigrationIntegratedReview.requireMatchingReadback(approved, approved.review.identity.scope, snapshot, checkpoint)
        fun rows(table: String) = snapshot.tables.getValue(table)
        val employees = rows("employees").associateBy { checkpoint(); it.str("id") }
        val statuses = rows("statuses").associateBy { checkpoint(); it.str("id") }
        val grants = rows("leave_permission_grants").associateBy { checkpoint(); it.str("id") }
        val periods = rows("employee_membership_periods").groupBy({ checkpoint(); it.str("employee_id") },
            { Period(LocalDate.parse(it.str("start_date")), it.opt("end_date")?.let(LocalDate::parse)) })
            .mapValues { (_, history) -> history.sortedBy { it.start } }
        val periodIndex = periods.flatMap { (employee, history) -> history.map { (employee to it.start) to it } }.toMap()
        val memberPeriods = rows("grant_member_periods").associate { r ->
            checkpoint(); val employee = r.str("employee_id")
            (r.str("grant_id") to employee) to periodIndex.getValue(employee to LocalDate.parse(r.str("period_start")))
        }
        val index = HashMap<Key, MutableList<Audit>>()
        val summaries = HashMap<Summary, Int>()
        val auditIds = HashSet<Long>()
        for (r in rows("audit_logs")) {
            checkpoint()
            val auditId = r.fields.getValue("id") as Long
            check(auditId > 0 && auditIds.add(auditId))
            val action = r.str("action_name")
            val actor = r.opt("actor_user_id")
            val tx = r.opt("transaction_id")?.takeIf { it.isNotBlank() }
            val before = r.opt("before_details")
            if (action == "اعتماد التمام اليومي" && tx != null && actor != null && before != null) {
                val key = Summary(tx, actor, before)
                summaries[key] = (summaries[key] ?: 0) + 1
            }
            if (action in setOf("تغيير سجل التمام", "استدراك حالة سابقة", "استدراك استثنائي لشهر مغلق")) {
                val after = r.opt("after_details") ?: continue
                val target = r.opt("target_display") ?: continue
                val key = Key(action, actor, target, after)
                index.getOrPut(key) { mutableListOf() }.add(Audit(auditId, tx, r.opt("created_at"), before))
            }
        }
        // Exact current display labels are intentionally conservative after a rename.
        // Even identical labels for different employees cannot establish a unique candidate.
        val labels = employees.mapValues { (_, e) -> checkpoint(); "${e.str("full_name")} (${e.str("employee_code")})" }
        val labelCounts = labels.values.groupingBy { it }.eachCount()
        val result = ArrayList<Entry>()
        val memberCandidates = HashMap<Pair<String,String>, MutableList<Long>>()
        val memberAmbiguous = HashSet<Pair<String,String>>()
        val memberInconsistent = HashSet<Pair<String,String>>()
        val auditClaims = HashMap<Long, Int>()
        val attendanceMembers = HashMap<String, Pair<String,String>>()
        for (r in rows("daily_attendance")) {
            checkpoint()
            val id = r.str("id"); val source = r.str("source_type")
            val employee = r.str("employee_id"); val day = r.str("attendance_date")
            val grantId = r.opt("grant_id"); val actor = r.opt("approved_by_user_id")
            val approvedAt = r.opt("approved_at"); val reason = r.opt("reason") ?: "-"
            val status = statuses.getValue(r.str("status_id")); val label = labels.getValue(employee)
            val grant = grantId?.let { grants.getValue(it) }
            val memberKey = grantId?.let { it to employee }
            val date = LocalDate.parse(day)
            val history = periods.getValue(employee)
            val position = history.binarySearchBy(date) { it.start }.let { if (it >= 0) it else -it - 2 }
            val covered = history.getOrNull(position)?.contains(date) == true
            val linked = memberKey?.let { memberPeriods.getValue(it).contains(date) } ?: true
            // The integrated review intentionally allows inactive legacy rows outside membership.
            // Preserve them, but never treat matching audit text as operational provenance.
            if (!covered || !linked) {
                result.add(Entry(id, if (memberKey != null) Finding.INCONSISTENT else Finding.MISSING, null))
                if (memberKey != null) attendanceMembers[id] = memberKey
                continue
            }
            val key = when (source) {
                "grant_auto", "manual" -> Key("تغيير سجل التمام", actor, "$label | $day",
                    "الحالة: ${status.str("id")} | الإجازة/الإذن: ${grantId ?: "-"} | السبب: $reason")
                "correction", "exceptional_correction" -> Key(if (source == "correction") "استدراك حالة سابقة" else "استدراك استثنائي لشهر مغلق", actor,
                    "$label | $day", "${status.str("name")} | التاريخ: $day | السبب: $reason")
                "auto_rollover", "smart_pending" -> {
                    // The original rollover records only a batch summary, not per-row audit links.
                    result.add(Entry(id, Finding.BATCH_ONLY, null)); continue
                }
                else -> error("Unknown source")
            }
            val inconsistent = when (source) {
                "grant_auto" -> grant == null || grant.fields.getValue("is_frozen") != 1L ||
                    status.opt("code_key") != grant.str("grant_type") || r.opt("pending_origin_type") != null
                else -> grant != null || r.opt("pending_origin_type") != null
            }
            // A later system-generated grant day has no individual approval audit.
            val candidate = if (!inconsistent && actor != null && labelCounts.getValue(label) == 1) {
                val matches = index[key].orEmpty().filter { a ->
                    checkpoint()
                    a.transaction != null && !a.before.isNullOrBlank() && near(approvedAt, a.time) &&
                        (source != "grant_auto" || (actor == grant!!.opt("created_by_user_id") &&
                            near(grant.opt("created_at"), a.time) &&
                            summaries[Summary(a.transaction, actor, "الفترة: ${grant.str("start_date")} إلى ${grant.str("end_date")}")] == 1))
                }
                matches
            } else emptyList()
            for (match in candidate) { checkpoint(); auditClaims[match.id] = Math.addExact(auditClaims[match.id] ?: 0, 1) }
            val finding = when {
                inconsistent -> Finding.INCONSISTENT
                labelCounts.getValue(label) != 1 -> Finding.AMBIGUOUS
                candidate.size > 1 -> Finding.AMBIGUOUS
                candidate.isEmpty() -> if (source == "grant_auto" && actor == null) Finding.BATCH_ONLY else Finding.MISSING
                else -> Finding.CANDIDATE
            }
            val auditId = candidate.singleOrNull()?.id?.takeIf { finding == Finding.CANDIDATE }
            result.add(Entry(id, finding, auditId))
            if (memberKey != null) attendanceMembers[id] = memberKey
        }
        // Invalidate every competing claim, not only the last processed row.
        for (i in result.indices) {
            checkpoint()
            var entry = result[i]
            if (entry.auditId?.let { auditClaims.getValue(it) > 1 } == true) {
                entry = Entry(entry.attendanceId, Finding.AMBIGUOUS, null)
                result[i] = entry
            }
            val memberKey = attendanceMembers[entry.attendanceId] ?: continue
            when (entry.finding) {
                Finding.CANDIDATE -> memberCandidates.getOrPut(memberKey) { mutableListOf() }.add(checkNotNull(entry.auditId))
                Finding.AMBIGUOUS -> memberAmbiguous.add(memberKey)
                Finding.INCONSISTENT -> memberInconsistent.add(memberKey)
                else -> Unit
            }
        }
        val members = rows("leave_permission_members").map { r ->
            checkpoint(); val g = r.str("grant_id"); val e = r.str("employee_id"); val key = g to e
            val candidates = memberCandidates[key].orEmpty()
            val grant = grants.getValue(g)
            val overlaps = memberPeriods.getValue(key).overlaps(LocalDate.parse(grant.str("start_date")), LocalDate.parse(grant.str("end_date")))
            val finding = when {
                !overlaps || key in memberInconsistent -> Finding.INCONSISTENT
                key in memberAmbiguous -> Finding.AMBIGUOUS
                candidates.isEmpty() -> Finding.MISSING
                else -> Finding.CANDIDATE
            }
            // A grant may legitimately have one audit per day. Pick the smallest original
            // audit ID deterministically as a review candidate, never as a receipt.
            Member(g,e,finding,candidates.minOrNull()?.takeIf { finding == Finding.CANDIDATE })
        }
        checkpoint()
        Report(Collections.unmodifiableList(result), Collections.unmodifiableList(members))
    } catch (_: Exception) { throw Rejected() }
}
