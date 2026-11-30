package com.altamam.app.data.local

import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.ResolverStyle
import java.util.Collections
import java.util.UUID

/** Offline field coverage and lossless historical projection, not a write plan.
 * Every extracted field must be classified; absent cloud fields remain blockers.
 * Historical and partial operational previews are separate. Never treat an
 * empty blocker table or a matching preview as permission to write to PostgreSQL.
 */
internal object MigrationFieldProjection {
    class Rejected : IllegalStateException("Migration field projection rejected")
    private data class Rule(val target: String?, val fields: Map<String, String>)
    // Source column = candidate destination column; ! means an unresolved mapping.
    // Candidate columns are not proof that their types or semantics match.
    private fun rule(target: String?, specification: String): Rule {
        val pairs = specification.split(' ').map { token ->
            val parts = token.split('=', limit = 2)
            parts[0] to (parts.getOrNull(1) ?: parts[0])
        }
        check(pairs.map { it.first }.distinct().size == pairs.size)
        return Rule(target, pairs.toMap())
    }
    private val rules = linkedMapOf(
        "shifts" to rule("at_shifts", "id name is_default_unassigned=! created_at=! updated_at=!"),
        "statuses" to rule("at_statuses", "id code_key name symbol color_hex text_color_hex=! is_system=! is_smart_pending=! is_archived=archived sort_order=! created_at=! updated_at=!"),
        "status_definition_history" to rule("at_status_history", "id=! status_id effective_date name symbol color_hex text_color_hex=! created_at=! source_rowid=revision"),
        "employees" to rule("at_employees", "id employee_code rank full_name shift_id joined_date is_active=active removed_date imported_unknown_shift_name=! version=! created_at=! updated_at=!"),
        "employee_membership_periods" to rule("at_employee_membership_periods", "employee_id start_date end_date"),
        "employee_code_registry" to rule("at_employee_code_registry", "employee_code employee_id registered_at"),
        "employee_history" to rule("at_employee_history", "id=! employee_id effective_date employee_code full_name rank shift_id shift_name_snapshot=! changed_by_user_id=! changed_by_name=! created_at=! source_rowid=revision"),
        "users" to rule("at_memberships", "id=user_id username=! full_name=! role linked_employee_id is_active=active is_protected_root=! created_at=! updated_at=!"),
        "leave_permission_grants" to rule("at_leave_permission_grants", "id grant_type scope_type source_shift_id source_shift_name_snapshot start_date end_date reason created_by_user_id created_at is_frozen"),
        "leave_permission_members" to rule("at_leave_permission_members", "grant_id employee_id"),
        "grant_member_periods" to rule("at_grant_member_periods", "grant_id employee_id period_start"),
        "excluded_attendance" to rule("at_excluded_attendance", "id=source_id employee_id attendance_date status_id source_type grant_id pending_origin_type reason approved_by_user_id approved_by_name approved_at version"),
        "daily_attendance" to rule("at_attendance", "id=! employee_id attendance_date=official_date status_id source_type=! grant_id=! pending_origin_type=! reason=! approved_by_user_id=! approved_by_name=! approved_at=! version=revision"),
        "audit_logs" to rule("at_imported_audit_events", "id=source_id action_name actor_user_id actor_name target_display created_at before_details after_details transaction_id"),
        "import_runs" to rule(null, "id=! actor_user_id=! created_at=! total_rows=! imported_count=! rejected_count=!"),
        "import_row_results" to rule(null, "run_id=! excel_row_number=! outcome=! employee_id=! details=!"),
        "reminder_notes" to rule("at_reminder_notes", "id title message author=! created_at reminder_date reminder_time repeat_count interval_minutes stopped deleted legacy_single=! source_rowid=!"),
        "reminder_deliveries" to rule("at_reminder_reads", "note_id user_id shown_count next_at"),
        "system_meta" to rule(null, "meta_key=! meta_value=!")
    )
    private val implemented = setOf("employee_membership_periods", "leave_permission_members", "grant_member_periods", "excluded_attendance", "audit_logs")

    data class Coverage(val sourceTable: String, val destinationTable: String?, val candidateFields: Int,
                        val unresolvedFields: List<String>, val implemented: Boolean)
    fun coverage(): List<Coverage> = guarded {
        val source = MigrationSourceSnapshot.projectionColumns()
        check(source.keys == rules.keys)
        rules.map { (table, rule) ->
            check(source.getValue(table).toSet() == rule.fields.keys)
            val unresolved = rule.fields.filterValues { it == "!" }.keys.toList()
            val candidates = rule.fields.values.filter { it != "!" }
            check(candidates.distinct().size == candidates.size)
            check(rule.target != null || candidates.isEmpty())
            check(table !in implemented || unresolved.isEmpty())
            Coverage(table, rule.target, candidates.size, Collections.unmodifiableList(unresolved), table in implemented)
        }
    }
    // These projections cover all currently defined destination columns, but
    // six source tables still have fields without a lossless destination.
    private val operational = setOf("shifts", "statuses", "employees", "employee_code_registry",
        "status_definition_history", "employee_history", "daily_attendance")

    /** Explicitly partial operational preview. No side effects or permission to write.
     * History rowid preserves the order used by the source snapshot; it is not an
     * existing server revision or a license to merge with a nonempty destination.
     * Registry timestamps are interpreted in the official zone only for the legacy
     * offset-free format. Ambiguous/nonexistent local times fail closed.
     */
    fun operationalPreview(approved: MigrationIntegratedReview.Approved,
                           snapshot: MigrationSourceSnapshot.Snapshot,
                           checkpoint: () -> Unit): Preview = guarded {
        coverage()
        val identity = approved.review.identity
        MigrationIntegratedReview.requireMatchingReadback(approved, identity.scope, snapshot, checkpoint)
        val org = identity.scope.organization.toString()
        fun text(v: Any?): String = (v as String).also { check('\u0000' !in it) }
        fun required(v: Any?, max: Int): String = text(v).also {
            val trimmed = it.trim(' ')
            check(trimmed.codePointCount(0, trimmed.length) in 1..max)
        }
        fun date(v: Any?): String = text(v).also { val d = LocalDate.parse(it); check(d.year in 1..9999 && d.toString() == it) }
        fun positive(v: Any?): Long = (v as Long).also { check(it > 0) }
        fun flag(v: Any?): Boolean = when (v) { 0L -> false; 1L -> true; else -> error("Invalid flag") }
        fun color(v: Any?): String = text(v).also { check(it.matches(Regex("#[0-9A-Fa-f]{6}"))) }
        val localFormat = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss").withResolverStyle(ResolverStyle.STRICT)
        val offsetFormat = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ssXXX").withResolverStyle(ResolverStyle.STRICT)
        val zoneRules = ZoneId.of("Asia/Aden").rules
        fun timestamp(v: Any?): String {
            val raw = text(v)
            val instant = if (raw.length == 19) {
                val local = LocalDateTime.parse(raw, localFormat)
                check(local.year in 1..9999 && local.format(localFormat) == raw)
                val offsets = zoneRules.getValidOffsets(local)
                check(offsets.size == 1)
                local.toInstant(offsets.single())
            } else {
                val offset = OffsetDateTime.parse(raw, offsetFormat)
                check(offset.year in 1..9999 && offset.format(offsetFormat) == raw)
                offset.toInstant()
            }
            check(instant.atOffset(java.time.ZoneOffset.UTC).year in 1..9999)
            return instant.toString()
        }
        fun resolve(kind: MigrationIdentityMap.Kind, v: Any?): String = identity.resolve(kind, text(v)).toString()
        val output = linkedMapOf<String, List<MigrationSourceSnapshot.Row>>()
        var count = 0
        val registry = hashMapOf<String, String>()
        for (row in snapshot.tables.getValue("employee_code_registry")) {
            checkpoint()
            check(registry.put(required(row.fields.getValue("employee_code"), 128), text(row.fields.getValue("employee_id"))) == null)
        }
        for (table in listOf("employees", "employee_history")) {
            for (row in snapshot.tables.getValue(table)) {
                checkpoint()
                val code = required(row.fields.getValue("employee_code"), 128)
                val owner = text(row.fields.getValue(if (table == "employees") "id" else "employee_id"))
                check(registry[code] == owner)
            }
        }
        for ((table, rule) in rules) {
            if (table !in operational) continue
            checkpoint()
            var previousHistoryRow = 0L
            val uniqueNames = hashSetOf<String>()
            val uniqueCodes = hashSetOf<String>()
            val uniqueSymbols = hashSetOf<String>()
            val rows = snapshot.tables.getValue(table).map { row ->
                checkpoint()
                val values = linkedMapOf<String, Any?>("organization_id" to org)
                for ((from, to) in rule.fields) {
                    if (to == "!") continue // retained in the approved source, not in this partial preview
                    val v = row.fields.getValue(from)
                    values[to] = when (from) {
                        "id" -> resolve(when (table) {
                            "shifts" -> MigrationIdentityMap.Kind.SHIFT
                            "statuses" -> MigrationIdentityMap.Kind.STATUS
                            "employees" -> MigrationIdentityMap.Kind.EMPLOYEE
                            else -> error("Unexpected identity")
                        }, v)
                        "employee_id" -> resolve(MigrationIdentityMap.Kind.EMPLOYEE, v)
                        "shift_id" -> resolve(MigrationIdentityMap.Kind.SHIFT, v)
                        "status_id" -> resolve(MigrationIdentityMap.Kind.STATUS, v)
                        "joined_date", "effective_date", "attendance_date" -> date(v)
                        "removed_date" -> v?.let(::date)
                        "is_active", "is_archived" -> flag(v)
                        "color_hex" -> color(v)
                        "registered_at" -> timestamp(v)
                        "version" -> positive(v)
                        "source_rowid" -> positive(v).also { check(it > previousHistoryRow); previousHistoryRow = it }
                        "employee_code" -> required(v, 128)
                        "full_name" -> required(v, 300)
                        "name" -> if (table == "shifts") required(v, 200) else text(v)
                        else -> text(v)
                    }
                }
                if (table == "shifts" || table == "statuses") check(uniqueNames.add(values.getValue("name") as String))
                if (table == "statuses") {
                    check(uniqueCodes.add(values.getValue("code_key") as String))
                    check(uniqueSymbols.add(values.getValue("symbol") as String))
                }
                if (table == "employees") {
                    check(uniqueCodes.add(values.getValue("employee_code") as String))
                    val removed = values["removed_date"] as String?
                    check(removed == null || removed >= values.getValue("joined_date") as String)
                }
                count++
                MigrationSourceSnapshot.Row(values)
            }
            output[checkNotNull(rule.target)] = rows
        }
        checkpoint()
        Preview(output, count)
    }

    /** Reviewed mappings are supplied by the caller, never inferred from display names.
     * This is a local preview, not proof of Auth ownership or approval to grant access.
     * Original account metadata, note authors and receipt history remain unresolved.
     */
    data class AccountBinding(val localId: String, val authId: UUID, val role: String,
                              val active: Boolean, val linkedEmployeeId: String?, val scope: List<String>?) {
        override fun toString() = "MigrationAccountBinding(redacted)"
    }
    fun accountGrantPreview(approved: MigrationIntegratedReview.Approved,
                            snapshot: MigrationSourceSnapshot.Snapshot,
                            bindings: List<AccountBinding>, noteAuthors: Map<String, String>,
                            archivedNoteIds: Set<String> = emptySet(), checkpoint: () -> Unit): Preview = guarded {
        val stableBindings = bindings.map { it.copy(scope = it.scope?.toList()) }
        val authors = LinkedHashMap(noteAuthors)
        val archive = HashSet(archivedNoteIds)
        coverage()
        val identity = approved.review.identity
        MigrationIntegratedReview.requireMatchingReadback(approved, identity.scope, snapshot, checkpoint)
        val org = identity.scope.organization.toString()
        fun text(v: Any?): String = (v as String).also { check('\u0000' !in it) }
        fun id(v: Any?): String = text(v).also { check(it.isNotBlank()) }
        fun flag(v: Any?): Boolean = when (v) { 0L -> false; 1L -> true; else -> error("Invalid flag") }
        fun date(v: Any?): String = text(v).also { val d = LocalDate.parse(it); check(d.year in 1..9999 && d.toString() == it) }
        fun time(v: Any?): String = text(v).also { check(it.matches(Regex("(?:[01][0-9]|2[0-3]):[0-5][0-9]"))) }
        fun length(v: Any?, max: Int): String = text(v).also { val t = it.trim(' '); check(t.codePointCount(0,t.length) in 1..max) }
        fun timestamp(v: Any?): String {
            val raw = text(v)
            val local = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss").withResolverStyle(ResolverStyle.STRICT)
            val offset = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ssXXX").withResolverStyle(ResolverStyle.STRICT)
            val instant = if (raw.length == 19) {
                val dt = LocalDateTime.parse(raw, local)
                check(dt.year in 1..9999 && dt.format(local) == raw)
                val offsets = ZoneId.of("Asia/Aden").rules.getValidOffsets(dt)
                check(offsets.size == 1); dt.toInstant(offsets.single())
            } else {
                val dt = OffsetDateTime.parse(raw, offset)
                check(dt.year in 1..9999 && dt.format(offset) == raw); dt.toInstant()
            }
            check(instant.atOffset(java.time.ZoneOffset.UTC).year in 1..9999)
            return instant.toString()
        }
        fun resolve(kind: MigrationIdentityMap.Kind, v: Any?) = identity.resolve(kind,id(v)).toString()
        val accounts = snapshot.tables.getValue("users")
        check(stableBindings.size == accounts.size)
        val byId = linkedMapOf<String, AccountBinding>()
        val noteRows = snapshot.tables.getValue("reminder_notes")
        check(archive.size <= noteRows.size && authors.size == noteRows.size - archive.size)
        check(authors.keys.intersect(archive).isEmpty())
        var scopeCount = 0L
        val authIds = hashSetOf<UUID>()
        for (binding in stableBindings) {
            checkpoint()
            check(binding.authId != UUID(0,0) && authIds.add(binding.authId))
            scopeCount += binding.scope?.size ?: 0
            check(scopeCount <= 250_000 && (binding.scope?.size ?: 0) <= snapshot.tables.getValue("employees").size)
            check(byId.put(id(binding.localId), binding.copy(scope = binding.scope?.toList())) == null)
        }
        val activeEmployees = hashMapOf<String, Boolean>()
        for (row in snapshot.tables.getValue("employees")) {
            checkpoint(); check(activeEmployees.put(id(row.fields.getValue("id")),flag(row.fields.getValue("is_active"))) == null)
        }
        val members = mutableListOf<MigrationSourceSnapshot.Row>()
        val scopes = mutableListOf<MigrationSourceSnapshot.Row>()
        val seen = hashSetOf<String>()
        var roots = 0
        for (row in accounts) {
            checkpoint()
            val f = row.fields; val localId = id(f.getValue("id")); check(seen.add(localId))
            val b = byId.getValue(localId)
            val role = text(f.getValue("role")); val active = flag(f.getValue("is_active"))
            val protected = flag(f.getValue("is_protected_root")); val link = f.getValue("linked_employee_id")?.let(::id)
            check(role in setOf("super_admin", "admin", "supervisor"))
            check(b.role == role && b.active == active && b.linkedEmployeeId == link)
            check(protected == (role == "super_admin"))
            if (protected) { check(active && link == null); roots++ }
            if (link != null) check(link in activeEmployees)
            if (role == "supervisor" && active) {
                check(link != null && activeEmployees[link] == true && b.scope != null)
            } else check(b.scope.isNullOrEmpty())
            val scopeSeen = hashSetOf<String>()
            for (employee in b.scope.orEmpty()) {
                checkpoint(); check(employee in activeEmployees && scopeSeen.add(employee))
                scopes.add(MigrationSourceSnapshot.Row(linkedMapOf("organization_id" to org,
                    "user_id" to b.authId.toString(), "employee_id" to resolve(MigrationIdentityMap.Kind.EMPLOYEE,employee))))
            }
            members.add(MigrationSourceSnapshot.Row(linkedMapOf("organization_id" to org,"user_id" to b.authId.toString(),
                "role" to role,"linked_employee_id" to link?.let { resolve(MigrationIdentityMap.Kind.EMPLOYEE,it) },"active" to active)))
        }
        check(roots == 1 && seen == byId.keys)
        fun auth(v: Any?) = byId.getValue(id(v)).authId.toString()
        val grants = snapshot.tables.getValue("leave_permission_grants").map { row ->
            checkpoint(); val f = row.fields
            val type = text(f.getValue("grant_type")); val scope = text(f.getValue("scope_type"))
            check(type in setOf("leave","permission") && scope in setOf("individual","shift_group"))
            val shift = f.getValue("source_shift_id")?.let { resolve(MigrationIdentityMap.Kind.SHIFT,it) }
            val shiftName = f.getValue("source_shift_name_snapshot")?.let(::text)
            if (scope == "shift_group") check(type == "leave" && shift != null && !shiftName.isNullOrBlank())
            val start = date(f.getValue("start_date")); val end = date(f.getValue("end_date")); check(end >= start)
            val reason = text(f.getValue("reason")); check(reason.codePointCount(0,reason.length) <= 4000)
            MigrationSourceSnapshot.Row(linkedMapOf("organization_id" to org,"id" to resolve(MigrationIdentityMap.Kind.GRANT,f.getValue("id")),
                "grant_type" to type,"scope_type" to scope,"source_shift_id" to shift,"source_shift_name_snapshot" to shiftName,
                "start_date" to start,"end_date" to end,"reason" to reason,"created_by_user_id" to f.getValue("created_by_user_id")?.let(::auth),
                "created_at" to timestamp(f.getValue("created_at")),"is_frozen" to flag(f.getValue("is_frozen"))))
        }
        val noteIds = hashSetOf<String>()
        val notes = noteRows.mapNotNull { row ->
            checkpoint(); val f = row.fields; val localId = id(f.getValue("id")); check(noteIds.add(localId))
            if (localId in archive) return@mapNotNull null // retained by reminderEvidencePreview
            // Enforce the same no-replay policy even for direct preview callers.
            check(f.getValue("stopped") == 1L && f.getValue("reminder_date") != null)
            // Names may be duplicated or changed: require a separately reviewed per-note binding.
            id(f.getValue("author"))
            val author = auth(authors.getValue(localId))
            val repeat = f.getValue("repeat_count") as Long; val interval = f.getValue("interval_minutes") as Long
            val stopped = flag(f.getValue("stopped")); val deleted = flag(f.getValue("deleted"))
            check(repeat in 1L..100L && interval in setOf(5L,15L,30L,45L,60L) && (!deleted || stopped))
            check(!flag(f.getValue("legacy_single")) || repeat == 1L)
            MigrationSourceSnapshot.Row(linkedMapOf("organization_id" to org,"id" to resolve(MigrationIdentityMap.Kind.NOTE,localId),
                "title" to length(f.getValue("title"),120),"message" to length(f.getValue("message"),2000),"author_user_id" to author,
                "created_at" to timestamp(f.getValue("created_at")),"reminder_date" to date(f.getValue("reminder_date")),
                "reminder_time" to time(f.getValue("reminder_time")),"repeat_count" to repeat,"interval_minutes" to interval,
                "stopped" to stopped,"deleted" to deleted))
        }
        check(noteIds == authors.keys + archive)
        val output = linkedMapOf(checkNotNull(rules.getValue("users").target) to members,
            "at_supervisor_scope" to scopes,checkNotNull(rules.getValue("leave_permission_grants").target) to grants,
            checkNotNull(rules.getValue("reminder_notes").target) to notes)
        checkpoint()
        Preview(output,output.values.sumOf { it.size })
    }

    /** Preserve original active rows in an immutable migration snapshot.
     * Supplements, never replaces, the live at_attendance projection. The eight
     * fields missing from the live projection remain evidence, not live semantics.
     */
    private val activeEvidence = rule("at_imported_active_attendance",
        "id=source_id employee_id attendance_date status_id source_type grant_id pending_origin_type reason approved_by_user_id approved_by_name approved_at version")

    fun activeAttendanceEvidencePreview(approved: MigrationIntegratedReview.Approved,
                                        snapshot: MigrationSourceSnapshot.Snapshot,
                                        sourceSnapshotId: UUID, checkpoint: () -> Unit): Preview = guarded {
        coverage()
        check(sourceSnapshotId != UUID(0, 0))
        check(activeEvidence.fields.keys == MigrationSourceSnapshot.projectionColumns().getValue("daily_attendance").toSet())
        val identity = approved.review.identity
        MigrationIntegratedReview.requireMatchingReadback(approved, identity.scope, snapshot, checkpoint)
        fun text(v: Any?): String = (v as String).also { check('\u0000' !in it) }
        fun id(v: Any?): String = text(v).also { check(it.isNotBlank()) }
        val keys = hashSetOf<Pair<String, String>>()
        val ids = hashSetOf<String>()
        val rows = snapshot.tables.getValue("daily_attendance").map { row ->
            checkpoint()
            val values = linkedMapOf<String, Any?>("organization_id" to identity.scope.organization.toString(),
                "source_snapshot_id" to sourceSnapshotId.toString())
            for ((from, to) in activeEvidence.fields) {
                val v = row.fields.getValue(from)
                values[to] = when (from) {
                    "id" -> id(v).also { check(ids.add(it)) }
                    "employee_id" -> identity.resolve(MigrationIdentityMap.Kind.EMPLOYEE, id(v)).toString()
                    "status_id" -> identity.resolve(MigrationIdentityMap.Kind.STATUS, id(v)).toString()
                    "grant_id" -> v?.let { identity.resolve(MigrationIdentityMap.Kind.GRANT, id(it)).toString() }
                    "attendance_date" -> text(v).also { val d = LocalDate.parse(it); check(d.year in 1..9999 && d.toString() == it) }
                    "version" -> (v as Long).also { check(it > 0) }
                    "pending_origin_type", "reason", "approved_by_user_id", "approved_by_name" -> v?.let(::text)
                    else -> text(v)
                }
            }
            check(keys.add((values.getValue("employee_id") as String) to (values.getValue("attendance_date") as String)))
            MigrationSourceSnapshot.Row(values)
        }
        checkpoint()
        Preview(mapOf(checkNotNull(activeEvidence.target) to rows), rows.size)
    }

    // Preserve original history separately from operational revisions. Actor IDs
    // and timestamps are evidence, never a source of authorization.
    private val originalHistory = linkedMapOf(
        "employee_history" to rule("at_imported_employee_history", "id=source_id employee_id effective_date employee_code full_name rank shift_id shift_name_snapshot changed_by_user_id changed_by_name created_at source_rowid"),
        "status_definition_history" to rule("at_imported_status_history", "id=source_id status_id effective_date name symbol color_hex text_color_hex created_at source_rowid")
    )
    fun originalHistoryPreview(approved: MigrationIntegratedReview.Approved,
                               snapshot: MigrationSourceSnapshot.Snapshot,
                               sourceSnapshotId: UUID, checkpoint: () -> Unit): Preview = guarded {
        check(sourceSnapshotId != UUID(0, 0))
        val identity = approved.review.identity
        MigrationIntegratedReview.requireMatchingReadback(approved, identity.scope, snapshot, checkpoint)
        fun text(v: Any?): String = (v as String).also { check('\u0000' !in it) }
        fun id(v: Any?): String = text(v).also { check(it.isNotBlank()) }
        val output = linkedMapOf<String, List<MigrationSourceSnapshot.Row>>()
        var count = 0
        for ((table, rule) in originalHistory) {
            check(rule.fields.keys == MigrationSourceSnapshot.projectionColumns().getValue(table).toSet())
            val ids = hashSetOf<String>()
            var previous = 0L
            val rows = snapshot.tables.getValue(table).map { row ->
                checkpoint()
                val values = linkedMapOf<String, Any?>("organization_id" to identity.scope.organization.toString(),
                    "source_snapshot_id" to sourceSnapshotId.toString())
                for ((from, to) in rule.fields) {
                    val v = row.fields.getValue(from)
                    values[to] = when (from) {
                        "id" -> id(v).also { check(ids.add(it)) }
                        "employee_id" -> identity.resolve(MigrationIdentityMap.Kind.EMPLOYEE, id(v)).toString()
                        "shift_id" -> identity.resolve(MigrationIdentityMap.Kind.SHIFT, id(v)).toString()
                        "status_id" -> identity.resolve(MigrationIdentityMap.Kind.STATUS, id(v)).toString()
                        "source_rowid" -> (v as Long).also { check(it > previous); previous = it }
                        "effective_date" -> text(v).also { val d = LocalDate.parse(it); check(d.year in 1..9999 && d.toString() == it) }
                        "shift_name_snapshot", "changed_by_user_id" -> v?.let(::text)
                        else -> text(v)
                    }
                }
                count++
                MigrationSourceSnapshot.Row(values)
            }
            output[checkNotNull(rule.target)] = rows
        }
        checkpoint()
        Preview(output, count)
    }

    // Raw local reminder IDs and delivery user IDs are evidence, not Auth identities.
    // Preserve undated legacy notes and epoch milliseconds without inventing read_at.
    private val reminderEvidence = linkedMapOf(
        "reminder_notes" to rule("at_imported_reminder_notes", "id=source_id title message author created_at reminder_date reminder_time repeat_count interval_minutes stopped deleted legacy_single source_rowid"),
        "reminder_deliveries" to rule("at_imported_reminder_deliveries", "note_id=source_note_id user_id=source_user_id shown_count next_at=next_at_millis")
    )
    fun reminderEvidencePreview(approved: MigrationIntegratedReview.Approved,
                                snapshot: MigrationSourceSnapshot.Snapshot,
                                sourceSnapshotId: UUID, checkpoint: () -> Unit): Preview = guarded {
        check(sourceSnapshotId != UUID(0, 0))
        val identity = approved.review.identity
        MigrationIntegratedReview.requireMatchingReadback(approved, identity.scope, snapshot, checkpoint)
        fun text(v: Any?): String = (v as String).also { check('\u0000' !in it) }
        fun nonblank(v: Any?): String = text(v).also { check(it.isNotBlank()) }
        fun flag(v: Any?): Boolean = when (v) { 0L -> false; 1L -> true; else -> error("Invalid flag") }
        fun base() = linkedMapOf<String, Any?>("organization_id" to identity.scope.organization.toString(),
            "source_snapshot_id" to sourceSnapshotId.toString())
        val limits = hashMapOf<String, Long>()
        val keys = hashSetOf<Pair<String, String>>()
        var previous = 0L
        val output = linkedMapOf<String, List<MigrationSourceSnapshot.Row>>()
        for ((table, rule) in reminderEvidence) {
            check(rule.fields.keys == MigrationSourceSnapshot.projectionColumns().getValue(table).toSet())
            output[checkNotNull(rule.target)] = snapshot.tables.getValue(table).map { row ->
                checkpoint()
                val f = row.fields
                val values = base()
                if (table == "reminder_notes") {
                    val id = nonblank(f.getValue("id"))
                    identity.resolve(MigrationIdentityMap.Kind.NOTE, id)
                    val repeats = (f.getValue("repeat_count") as Long).also { check(it in 1L..100L) }
                    check(limits.put(id, repeats) == null)
                    val stopped = flag(f.getValue("stopped")); val deleted = flag(f.getValue("deleted"))
                    val legacy = flag(f.getValue("legacy_single"))
                    check((!deleted || stopped) && (!legacy || repeats == 1L))
                    for ((from, to) in rule.fields) {
                        val v = f.getValue(from)
                        values[to] = when (from) {
                            "title", "message" -> nonblank(v).also { check(it.trim(' ').codePointCount(0, it.trim(' ').length) in 1..(if (from == "title") 120 else 2000)) }
                            "reminder_date" -> v?.let { text(it).also { raw -> val d = LocalDate.parse(raw); check(d.year in 1..9999 && d.toString() == raw) } }
                            "reminder_time" -> text(v).also { check(it.matches(Regex("(?:[01][0-9]|2[0-3]):[0-5][0-9]"))) }
                            "repeat_count" -> repeats
                            "interval_minutes" -> (v as Long).also { check(it in setOf(5L,15L,30L,45L,60L)) }
                            "stopped" -> stopped
                            "deleted" -> deleted
                            "legacy_single" -> legacy
                            "source_rowid" -> (v as Long).also { check(it > previous); previous = it }
                            else -> nonblank(v)
                        }
                    }
                } else {
                    val note = nonblank(f.getValue("note_id")); val user = nonblank(f.getValue("user_id"))
                    check(keys.add(note to user))
                    val shown = (f.getValue("shown_count") as Long).also { check(it in 1L..limits.getValue(note)) }
                    val next = (f.getValue("next_at") as Long).also { check(it >= 0) }
                    values["source_note_id"] = note; values["source_user_id"] = user
                    values["shown_count"] = shown; values["next_at_millis"] = next
                }
                MigrationSourceSnapshot.Row(values)
            }
        }
        checkpoint()
        Preview(output, output.values.sumOf { it.size })
    }

    // Import evidence is historical: the original actor is not a cloud Auth identity.
    private val importEvidence = linkedMapOf(
        "import_runs" to rule("at_imported_excel_runs", "id=source_id actor_user_id=source_actor_user_id created_at total_rows imported_count rejected_count"),
        "import_row_results" to rule("at_imported_excel_rows", "run_id=source_run_id excel_row_number outcome employee_id=source_employee_id details")
    )
    fun importEvidencePreview(approved: MigrationIntegratedReview.Approved,
                              snapshot: MigrationSourceSnapshot.Snapshot,
                              sourceSnapshotId: UUID, checkpoint: () -> Unit): Preview = guarded {
        check(sourceSnapshotId != UUID(0, 0))
        val identity = approved.review.identity
        MigrationIntegratedReview.requireMatchingReadback(approved, identity.scope, snapshot, checkpoint)
        fun text(v: Any?): String = (v as String).also { check('\u0000' !in it) }
        fun id(v: Any?): String = text(v).also { check(it.isNotBlank()) }
        fun count(v: Any?): Long = (v as Long).also { check(it in 0L..Int.MAX_VALUE.toLong()) }
        data class Counts(val imported: Long, val rejected: Long, var seenImported: Long = 0, var seenRejected: Long = 0)
        val runs = hashMapOf<String, Counts>()
        val keys = hashSetOf<Pair<String, Long>>()
        val output = linkedMapOf<String, List<MigrationSourceSnapshot.Row>>()
        for ((table, rule) in importEvidence) {
            check(rule.fields.keys == MigrationSourceSnapshot.projectionColumns().getValue(table).toSet())
            output[checkNotNull(rule.target)] = snapshot.tables.getValue(table).map { row ->
                checkpoint()
                val f = row.fields
                val values = linkedMapOf<String, Any?>("organization_id" to identity.scope.organization.toString(),
                    "source_snapshot_id" to sourceSnapshotId.toString())
                if (table == "import_runs") {
                    val key = id(f.getValue("id"))
                    val total = count(f.getValue("total_rows"))
                    val imported = count(f.getValue("imported_count")); val rejected = count(f.getValue("rejected_count"))
                    check(total > 0 && total == imported + rejected && runs.put(key, Counts(imported, rejected)) == null)
                    values["source_id"] = key
                    values["source_actor_user_id"] = id(f.getValue("actor_user_id"))
                    values["created_at"] = text(f.getValue("created_at"))
                    values["total_rows"] = total; values["imported_count"] = imported; values["rejected_count"] = rejected
                } else {
                    val run = id(f.getValue("run_id")); val counts = runs.getValue(run)
                    val number = (f.getValue("excel_row_number") as Long).also { check(it in 1L..1_048_576L) }
                    check(keys.add(run to number))
                    val outcome = text(f.getValue("outcome")); val employee = f.getValue("employee_id")
                    when (outcome) {
                        "imported" -> { identity.resolve(MigrationIdentityMap.Kind.EMPLOYEE, id(employee)); check(++counts.seenImported <= counts.imported) }
                        "rejected" -> { check(employee == null); check(++counts.seenRejected <= counts.rejected) }
                        else -> error("Unknown import outcome")
                    }
                    values["source_run_id"] = run; values["excel_row_number"] = number; values["outcome"] = outcome
                    values["source_employee_id"] = employee; values["details"] = text(f.getValue("details"))
                }
                check(values.keys == rule.fields.values.toSet() + setOf("organization_id", "source_snapshot_id"))
                MigrationSourceSnapshot.Row(values)
            }
        }
        for (counts in runs.values) {
            checkpoint()
            check(counts.seenImported == counts.imported && counts.seenRejected == counts.rejected)
        }
        checkpoint()
        Preview(output, output.values.sumOf { it.size })
    }

    // Exact source evidence for remaining definitions and non-secret account metadata.
    // No historical role, username, dataset marker or rollover date grants live authority.
    private val sourceEvidence = linkedMapOf(
        "shifts" to rule("at_imported_source_shifts", "id=source_id name=name is_default_unassigned=is_default_unassigned created_at=created_at updated_at=updated_at"),
        "statuses" to rule("at_imported_source_statuses", "id=source_id code_key=code_key name=name symbol=symbol color_hex=color_hex text_color_hex=text_color_hex is_system=is_system is_smart_pending=is_smart_pending is_archived=is_archived sort_order=sort_order created_at=created_at updated_at=updated_at"),
        "employees" to rule("at_imported_source_employees", "id=source_id employee_code=employee_code rank=rank full_name=full_name shift_id=shift_id joined_date=joined_date is_active=is_active removed_date=removed_date imported_unknown_shift_name=imported_unknown_shift_name version=version created_at=created_at updated_at=updated_at"),
        "users" to rule("at_imported_source_users", "id=source_id username=username full_name=full_name role=role linked_employee_id=linked_employee_id is_active=is_active is_protected_root=is_protected_root created_at=created_at updated_at=updated_at"),
        "system_meta" to rule("at_imported_source_meta", "meta_key=meta_key meta_value=meta_value")
    )
    fun sourceEvidencePreview(approved: MigrationIntegratedReview.Approved,
                              snapshot: MigrationSourceSnapshot.Snapshot,
                              sourceSnapshotId: UUID, checkpoint: () -> Unit): Preview = guarded {
        check(sourceSnapshotId != UUID(0, 0))
        val identity = approved.review.identity
        MigrationIntegratedReview.requireMatchingReadback(approved, identity.scope, snapshot, checkpoint)
        val flags = setOf("is_default_unassigned", "is_system", "is_smart_pending", "is_archived", "is_active", "is_protected_root")
        val nullable = setOf("removed_date", "imported_unknown_shift_name", "linked_employee_id")
        fun text(v: Any?): String = (v as String).also { check('\u0000' !in it) }
        val output = linkedMapOf<String, List<MigrationSourceSnapshot.Row>>()
        for ((table, rule) in sourceEvidence) {
            check(rule.fields.keys == MigrationSourceSnapshot.projectionColumns().getValue(table).toSet())
            val keys = hashSetOf<String>()
            output[checkNotNull(rule.target)] = snapshot.tables.getValue(table).map { row ->
                checkpoint()
                val f = row.fields
                val key = text(f.getValue(if (table == "system_meta") "meta_key" else "id"))
                check(key.isNotBlank() && keys.add(key))
                val values = linkedMapOf<String, Any?>("organization_id" to identity.scope.organization.toString(),
                    "source_snapshot_id" to sourceSnapshotId.toString())
                for ((from, to) in rule.fields) {
                    val v = f.getValue(from)
                    values[to] = when {
                        from in flags -> (v as Long).also { check(it == 0L || it == 1L) }
                        from == "version" -> (v as Long).also { check(it >= 1L) }
                        from == "sort_order" -> v as Long
                        from in nullable -> v?.let(::text)
                        else -> text(v)
                    }
                }
                if (table == "users") {
                    f.getValue("linked_employee_id")?.let { identity.resolve(MigrationIdentityMap.Kind.EMPLOYEE, text(it)) }
                }
                if (table == "system_meta" && key !in setOf("dataset_kind", "last_rollover_date")) {
                    check(key.matches(Regex("audit_deleted_sha256:[0-9a-f]{64}")))
                    val raw = text(f.getValue("meta_value")); val n = raw.toIntOrNull() ?: error("Invalid marker")
                    check(n > 0 && n.toString() == raw)
                }
                check(values.keys == rule.fields.values.toSet() + setOf("organization_id", "source_snapshot_id"))
                MigrationSourceSnapshot.Row(values)
            }
        }
        checkpoint()
        Preview(output, output.values.sumOf { it.size })
    }

    /** Classification gate, not operational readiness. Every unresolved primary field
     * must have an exact-source evidence rule; a mapping to a live column is not proof
     * of equivalent semantics. Auth credentials remain deliberately outside the snapshot. */
    fun unresolvedWithoutEvidence(): Map<String, List<String>> = guarded {
        val evidence = originalHistory + reminderEvidence + importEvidence + sourceEvidence + mapOf("daily_attendance" to activeEvidence)
        coverage().mapNotNull { row ->
            val preserved = evidence[row.sourceTable]?.fields?.keys.orEmpty()
            val missing = row.unresolvedFields.filterNot { it in preserved }
            if (missing.isEmpty()) null else row.sourceTable to Collections.unmodifiableList(missing)
        }.toMap()
    }

    /** Review every projection on the same approved snapshot. Only row counts survive
     * each group; no combined copy of all destination rows is retained. The result is
     * not a write authorization, proof of Auth ownership, or independent readback. */
    fun reviewAllProjections(approved: MigrationIntegratedReview.Approved,
                             snapshot: MigrationSourceSnapshot.Snapshot,
                             sourceSnapshotId: UUID, bindings: List<AccountBinding>,
                             noteAuthors: Map<String, String>, archivedNoteIds: Set<String> = emptySet(),
                             checkpoint: () -> Unit): Map<String, Int> = guarded {
        check(unresolvedWithoutEvidence().isEmpty())
        check(sourceSnapshotId != UUID(0, 0))
        val org = approved.review.identity.scope.organization.toString()
        // Capture reviewed choices once. The callback must not change which accounts or notes are projected.
        val stableBindings = bindings.map { it.copy(scope = it.scope?.toList()) }
        val stableAuthors = LinkedHashMap(noteAuthors)
        val archive = HashSet(archivedNoteIds)
        val notes = snapshot.tables.getValue("reminder_notes")
        val ids = notes.map { checkpoint(); it.fields.getValue("id") as String }.toSet()
        check(archive.all { it in ids })
        // Without exact read_at and live receipt semantics, an active imported note could replay.
        // A human must explicitly choose historical-only retention. Never fabricate a date or receipt.
        for (note in notes) {
            checkpoint(); val f = note.fields
            if (f.getValue("id") !in archive) check(f.getValue("stopped") == 1L && f.getValue("reminder_date") != null)
        }
        val expected = linkedMapOf<String, Int>()
        fun expect(table: String, count: Int) { check(expected.put(table, count) == null) }
        for (table in implemented + operational + setOf("users", "leave_permission_grants", "reminder_notes")) {
            expect(checkNotNull(rules.getValue(table).target), snapshot.tables.getValue(table).size -
                if (table == "reminder_notes") archive.size else 0)
        }
        for ((table, rule) in originalHistory + reminderEvidence + importEvidence + sourceEvidence + mapOf("daily_attendance" to activeEvidence)) {
            expect(checkNotNull(rule.target), snapshot.tables.getValue(table).size)
        }
        expect("at_imported_audit_deletions", snapshot.tables.getValue("system_meta").count {
            checkpoint(); (it.fields.getValue("meta_key") as String).startsWith("audit_deleted_sha256:")
        })
        val scopes = stableBindings.fold(0L) { n, binding -> checkpoint(); n + (binding.scope?.size ?: 0) }
        check(scopes <= 250_000)
        expect("at_supervisor_scope", scopes.toInt())
        val counts = linkedMapOf<String, Int>()
        fun accept(result: Preview) {
            check(!result.readyForWrite && result.projectedCount == result.tables.values.sumOf { it.size })
            for ((table, rows) in result.tables) {
                checkpoint(); check(rows.size == expected.getValue(table) && counts.put(table, rows.size) == null)
                for (row in rows) {
                    checkpoint(); check(row.fields.getValue("organization_id") == org)
                    if ("source_snapshot_id" in row.fields) check(row.fields.getValue("source_snapshot_id") == sourceSnapshotId.toString())
                }
            }
        }
        accept(preview(approved, snapshot, sourceSnapshotId, checkpoint))
        accept(operationalPreview(approved, snapshot, checkpoint))
        accept(accountGrantPreview(approved, snapshot, stableBindings, stableAuthors, archive, checkpoint))
        accept(activeAttendanceEvidencePreview(approved, snapshot, sourceSnapshotId, checkpoint))
        accept(originalHistoryPreview(approved, snapshot, sourceSnapshotId, checkpoint))
        accept(reminderEvidencePreview(approved, snapshot, sourceSnapshotId, checkpoint))
        accept(importEvidencePreview(approved, snapshot, sourceSnapshotId, checkpoint))
        accept(sourceEvidencePreview(approved, snapshot, sourceSnapshotId, checkpoint))
        check(counts == expected)
        checkpoint()
        Collections.unmodifiableMap(counts)
    }

    class Preview internal constructor(tables: Map<String, List<MigrationSourceSnapshot.Row>>, val projectedCount: Int) {
        val tables: Map<String, List<MigrationSourceSnapshot.Row>> = Collections.unmodifiableMap(tables.mapValuesTo(linkedMapOf()) {
            Collections.unmodifiableList(ArrayList(it.value))
        })
        // A separate, reviewed complete converter and independent readback are required.
        val readyForWrite: Boolean get() = false
        override fun toString() = "MigrationFieldPreview(counts=${tables.mapValues { it.value.size }},readyForWrite=false)"
    }
    private inline fun <T> guarded(block: () -> T): T = try { block() } catch (_: Exception) { throw Rejected() }
    fun preview(approved: MigrationIntegratedReview.Approved, snapshot: MigrationSourceSnapshot.Snapshot,
                sourceSnapshotId: UUID, checkpoint: () -> Unit): Preview = guarded {
        coverage()
        check(sourceSnapshotId != UUID(0, 0))
        val identity = approved.review.identity
        MigrationIntegratedReview.requireMatchingReadback(approved, identity.scope, snapshot, checkpoint)
        val org = identity.scope.organization.toString()
        fun text(v: Any?): String = (v as String).also { check('\u0000' !in it) }
        fun date(v: Any?): String = text(v).also { val d = LocalDate.parse(it); check(d.year in 1..9999 && d.toString() == it) }
        fun integer(v: Any?): Long = (v as Long).also { check(it > 0) }
        val output = linkedMapOf<String, List<MigrationSourceSnapshot.Row>>()
        var count = 0
        for ((table, rule) in rules) {
            if (table !in implemented) continue
            checkpoint()
            val keys = hashSetOf<List<Any?>>()
            val rows = snapshot.tables.getValue(table).map { row ->
                checkpoint()
                val values = linkedMapOf<String, Any?>("organization_id" to org)
                if (table == "audit_logs") values["source_snapshot_id"] = sourceSnapshotId.toString()
                for ((from, to) in rule.fields) {
                    val v = row.fields.getValue(from)
                    values[to] = when {
                        from == "employee_id" -> identity.resolve(MigrationIdentityMap.Kind.EMPLOYEE, text(v)).toString()
                        from == "status_id" -> identity.resolve(MigrationIdentityMap.Kind.STATUS, text(v)).toString()
                        from == "grant_id" -> if (v == null && table == "excluded_attendance") null else identity.resolve(MigrationIdentityMap.Kind.GRANT, text(v)).toString()
                        from in setOf("start_date", "end_date", "period_start", "attendance_date") -> if (v == null && from == "end_date") null else date(v)
                        from == "version" || (table == "audit_logs" && from == "id") -> integer(v)
                        table == "excluded_attendance" && from == "id" -> text(v).also { check(it.isNotBlank()) }
                        table == "audit_logs" && from in setOf("actor_user_id", "transaction_id") -> v?.let(::text)
                        table == "excluded_attendance" && from in setOf("pending_origin_type", "reason", "approved_by_user_id", "approved_by_name") -> v?.let(::text)
                        else -> text(v)
                    }
                }
                val key = when (table) {
                    "employee_membership_periods" -> listOf(values["employee_id"], values["start_date"])
                    "leave_permission_members", "grant_member_periods" -> listOf(values["grant_id"], values["employee_id"])
                    else -> listOf(values["source_id"])
                }
                check(keys.add(key)); count++
                MigrationSourceSnapshot.Row(values)
            }
            output[checkNotNull(rule.target)] = rows
        }
        // Split deletion markers from the remaining unresolved system metadata.
        val deletionKeys = hashSetOf<String>()
        output["at_imported_audit_deletions"] = snapshot.tables.getValue("system_meta").mapNotNull { row ->
            checkpoint()
            val key = text(row.fields.getValue("meta_key"))
            val value = text(row.fields.getValue("meta_value"))
            when (key) {
                "dataset_kind", "last_rollover_date" -> null // exact evidence is preserved by sourceEvidencePreview, never applied live
                else -> {
                    check(key.matches(Regex("audit_deleted_sha256:[0-9a-f]{64}")))
                    val digest = key.substringAfter(':')
                    val deleted = value.toIntOrNull() ?: error("Invalid count")
                    check(deleted > 0 && value == deleted.toString() && deletionKeys.add(digest))
                    count++
                    MigrationSourceSnapshot.Row(linkedMapOf("organization_id" to org,
                        "source_snapshot_id" to sourceSnapshotId.toString(), "event_digest" to digest, "deleted_count" to deleted.toLong()))
                }
            }
        }
        checkpoint()
        Preview(output, count)
    }
}
