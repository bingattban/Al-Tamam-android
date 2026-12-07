package com.altamam.app

import android.content.Context
import com.altamam.app.data.AlTamamRepository
import com.altamam.app.data.local.AlTamamDbHelper
import com.altamam.app.model.DomainException
import com.altamam.app.model.UserRole
import com.altamam.app.security.SessionManager
import com.altamam.app.util.DateUtils
import com.altamam.app.util.ExcelHelper
import java.io.ByteArrayOutputStream
import java.io.ByteArrayInputStream
import java.time.YearMonth
import java.util.UUID
import java.util.zip.ZipInputStream
import javax.xml.parsers.DocumentBuilderFactory

/** Disposable T16–T26/T30 repository fixture; T27 and PDF covered by the other runner checks. */
object MandatorySecondChecks {
    fun run(context: Context) {
        val tag = "DEMO-I2-${UUID.randomUUID()}"
        val name = "$tag.db"
        val password = "Demo-${UUID.randomUUID()}"
        val today = DateUtils.today()
        fun day(n: Long) = today.minusDays(n).toString()
        val leave = AlTamamDbHelper.STATUS_LEAVE_ID
        val permission = AlTamamDbHelper.STATUS_PERMISSION_ID
        val pending = AlTamamDbHelper.STATUS_PENDING_ID
        val present = AlTamamDbHelper.STATUS_PRESENT_ID
        try {
            AlTamamDbHelper(context, name).use { helper ->
                val repo = AlTamamRepository(context, helper, SessionManager(context, tag))
                repo.completeLocalRootSetup(password, password)
                val root = repo.login("superadmin", password)
                val db = helper.writableDatabase
                val shiftA = repo.addShift("DEMO I2 A")
                val shiftB = repo.addShift("DEMO I2 B")
                fun emp(code: String, suffix: String, joined: String = day(9)) =
                    repo.addEmployee("DEMO-I2-$code", "جندي", "تجريبي اسم رباعي $suffix", shiftA.id, joined, false)
                val a = emp("A", "ألف")
                val b = emp("B", "باء")
                val c = emp("C", "جيم")
                val ids = listOf(a.id,b.id,c.id)
                fun rows(sql: String, args: Array<String>? = null) = db.rawQuery(sql,args).use { cursor ->
                    buildList { while (cursor.moveToNext()) add(cursor.columnNames.indices.map { if (cursor.isNull(it)) null else cursor.getString(it) }) }
                }
                fun denied(block: () -> Unit) { try { block() } catch (_: DomainException) { return }; error("Expected DomainException") }
                // Five inclusive days; transfer on third day. Dates relative to the official clock.
                val group = repo.previewDailyApproval(ids, leave, day(8), day(4), "DEMO group", shiftA.id)
                check(group.members.map { it.id }.toSet() == ids.toSet())
                check(repo.approveDailyStatus(ids, leave, day(8), day(4), "DEMO group", shiftA.id, ids, group.signature) == 15)
                val grant = rows("SELECT id,source_shift_name_snapshot FROM leave_permission_grants WHERE source_shift_id=?", arrayOf(shiftA.id)).single()
                val grantId = checkNotNull(grant[0])
                check(grant[1] == shiftA.name)
                val members = rows("SELECT employee_id FROM leave_permission_members WHERE grant_id=? ORDER BY employee_id", arrayOf(grantId))
                val original = rows("SELECT * FROM daily_attendance ORDER BY id")
                val oldAudit = rows("SELECT * FROM audit_logs ORDER BY id")
                val overlap = repo.previewDailyApproval(listOf(b.id), permission, day(6), day(4), "DEMO conflict")
                check(overlap.conflicts.isNotEmpty())
                denied { repo.approveDailyStatus(listOf(b.id), permission, day(6), day(4), "DEMO conflict", expectedPreviewSignature = overlap.signature) }
                check(rows("SELECT * FROM daily_attendance ORDER BY id") == original && rows("SELECT * FROM audit_logs ORDER BY id") == oldAudit)
                repo.updateEmployee(b.id,b.version,b.employeeCode,b.rank,b.fullName,shiftB.id,day(6),false)
                val d = emp("D", "دال", day(6))
                repo.renameShift(shiftA.id,"DEMO I2 A renamed",shiftA.name)
                check(rows("SELECT employee_id FROM leave_permission_members WHERE grant_id=? ORDER BY employee_id", arrayOf(grantId)) == members)
                check(members.flatten().toSet() == ids.toSet())
                check(rows("SELECT source_shift_name_snapshot FROM leave_permission_grants WHERE id=?",arrayOf(grantId)).single().single() == shiftA.name)
                check(repo.getEmployeeAttendanceInRange(d.id,day(8),day(4)).isEmpty())
                db.execSQL("UPDATE system_meta SET meta_value=? WHERE meta_key='last_rollover_date'", arrayOf(day(4)))
                repo.runAutoRolloverIfNeeded()
                val records = repo.getEmployeeAttendanceInRange(b.id, day(8),day(0))
                check(records.size == 9 && records.take(5).all { it.first.grantId == grantId && it.first.statusId == leave })
                check(records.drop(5).all { it.first.statusId == pending && it.first.pendingOriginType == "leave" })
                val report = repo.generateReports(ids, day(8),day(0)).single { it.employee.id == b.id }
                check(report.historicalIdentityPeriods.map { it.shiftName }.distinct() == listOf(shiftA.name,shiftB.name))
                check(report.buckets.single { it.status.id == leave }.let { it.totalDays == 5 && it.groupLeaveDaysCount == 5 && it.individualDates.isEmpty() })
                check(report.buckets.single { it.status.id == pending }.let { it.totalDays == 4 && it.individualDates.size == 4 })
                val analytics = repo.getAnalytics(day(8),day(0),null,b.id)
                check(analytics.totalRecordedDays == 9 && analytics.pendingDays == 4 && analytics.presentDays == 0 && analytics.absentDays == 0)
                val early = repo.getAnalytics(day(8),day(4),null,b.id)
                check(early.totalRecordedDays == 5 && early.pendingDays == 0 && early.leaveDays == 5)
                // T20/T22: actual filtered workbook cells and historical per-day shift.
                for ((rec,status) in records) {
                    val date = DateUtils.parseDate(rec.attendanceDate)
                    val month = YearMonth.from(date)
                    val inA = rec.attendanceDate < day(6)
                    val correct = if (inA) shiftA.id else shiftB.id
                    val roster = repo.getMonthlyRoster(month,correct,b.employeeCode)
                    val row = roster.single { it.employeeId == b.id }
                    check(row.dayRecords[date.dayOfMonth] == rec && row.daySymbol(date.dayOfMonth) == status.symbol)
                    val other = repo.getMonthlyRoster(month,if (inA) shiftB.id else shiftA.id,b.employeeCode).firstOrNull { it.employeeId == b.id }
                    check(other == null || other.daySymbol(date.dayOfMonth) == "·")
                    val out = ByteArrayOutputStream()
                    ExcelHelper.exportMonthlyRosterToXlsx(out,month,roster,"DEMO", checkAccess = {})
                    val cells = sheetCells(out.toByteArray())
                    // Header is row 1; employee rows start at row 2. Locate the
                    // exported employee by the exact roster order, not a fixed row 3.
                    val employeeRow = roster.indexOfFirst { it.employeeId == b.id } + 2
                    val dayColumn = columnLetter(4 + date.dayOfMonth)
                    check(cells["B$employeeRow"] == b.employeeCode) { "Excel employee row mismatch" }
                    check(cells["${dayColumn}1"] == date.dayOfMonth.toString()) { "Excel day heading mismatch" }
                    check(cells["$dayColumn$employeeRow"] == status.symbol) {
                        "Excel status mismatch for ${rec.attendanceDate} at $dayColumn$employeeRow"
                    }
                }
                val home = repo.getHomeData()
                check(home.first.single { it.key == "total" }.count == home.second.size)
                check(home.first.filter { it.key != "total" }.sumOf { it.count } + home.second.count { it.status == null } == home.second.size)
                check(home.second.single { it.employee.id == d.id }.status == null)
                check(repo.getAttendanceGapsForDate(day(0)).any { it.id == d.id })
                val fix = repo.previewPastCorrectionImpact(b.id,day(3),day(3),present,"DEMO resolve")
                check(repo.applyPastCorrection(b.id,day(3),day(3),present,"DEMO resolve",false,fix.signature) == 4)
                denied { repo.previewPastCorrectionImpact(b.id,day(10),day(10),present,"DEMO expired") }
                fun excel(code: String, fullName: String, shift: String = shiftB.name, rank: String = "جندي") = listOf("1",code,rank,fullName,shift)
                val input = listOf(2 to excel("DEMO-DUP","اسم رباعي فرد أول"),3 to excel("DEMO-DUP","اسم رباعي فرد ثان"),
                    5 to excel("DEMO-SHORT","اسم قصير"),7 to excel("DEMO-MISSING","اسم رباعي فرد ثالث",rank=""),
                    8 to excel("DEMO-MATCH",a.fullName),9 to excel("DEMO-UNKNOWN","اسم رباعي فرد رابع","شفت غير معروف"),
                    10 to excel(a.employeeCode,"اسم رباعي فرد خامس"))
                val preview = repo.previewExcelImport(input)
                check(preview.rejectedRows.map { it.excelRowNumber }.toSet() == setOf(2,3,5,7,10))
                check(preview.validNewRows.map { it.excelRowNumber }.toSet() == setOf(8,9))
                check(preview.warningRows.single().excelRowNumber == 8 && preview.unknownShiftRows.single().excelRowNumber == 9)
                val result = repo.commitExcelImport(preview)
                check(result.importedCount == 2 && result.rejectedCount == 5)
                check(repo.listActiveEmployees("DEMO-UNKNOWN").single().let { it.shiftId == AlTamamDbHelper.SHIFT_UNASSIGNED_ID && it.importedUnknownShiftName == "شفت غير معروف" })
                // T30: reject second row, undo first row, run metadata and all success audit entries.
                val batch = repo.previewExcelImport(listOf(2 to excel("DEMO-ROLL-A","اسم رباعي فرد سادس"),3 to excel("DEMO-ROLL-B","اسم رباعي فرد سابع")))
                val before = rows("SELECT * FROM employees ORDER BY id")
                val beforeAudit = rows("SELECT * FROM audit_logs ORDER BY id")
                val beforeRuns = rows("SELECT * FROM import_runs ORDER BY id")
                db.execSQL("CREATE TRIGGER demo_i2_reject BEFORE INSERT ON employees WHEN NEW.employee_code='DEMO-ROLL-B' BEGIN SELECT RAISE(ABORT,'DEMO failure'); END")
                try { check(runCatching { repo.commitExcelImport(batch) }.isFailure) } finally { db.execSQL("DROP TRIGGER demo_i2_reject") }
                check(rows("SELECT * FROM employees ORDER BY id") == before && rows("SELECT * FROM audit_logs ORDER BY id") == beforeAudit && rows("SELECT * FROM import_runs ORDER BY id") == beforeRuns)
                val audit = repo.listAuditLogs()
                check(audit.any { it.actorUserId == root.id && it.beforeDetails.contains(shiftA.name) && it.afterDetails.contains("renamed") && !it.transactionId.isNullOrBlank() })
                check(audit.none { it.beforeDetails.contains(password) || it.afterDetails.contains(password) })
                // Reuse the active employee whose approved leave ended on day(4).
                // Do not add a row after the rollback snapshot: the roster must remain exact.
                val admin = repo.createUser("demoadmin", UserRole.ADMIN, "مدير اختبار معزول", a.id, password, password)
                check(admin.linkedEmployeeId == a.id)
                check(rows("SELECT * FROM employees ORDER BY id") == before)
                repo.logout()
                denied { repo.commitExcelImport(batch) }
                check(repo.login("demoadmin", password).id == admin.id)
                // Another authorized administrator must not commit the original user's preview.
                denied { repo.commitExcelImport(batch) }
                check(rows("SELECT * FROM employees ORDER BY id") == before)
                check(rows("SELECT * FROM import_runs ORDER BY id") == beforeRuns)
                db.rawQuery("PRAGMA foreign_key_check",null).use { check(!it.moveToFirst()) }
            }
        } finally {
            context.deleteDatabase(name)
            context.deleteSharedPreferences(tag)
        }
    }
    private fun columnLetter(index: Int): String {
        var n=index+1; var s=""
        while(n>0) { n--; s=('A'+n%26)+s; n/=26 }
        return s
    }
    private fun sheetCells(bytes: ByteArray): Map<String,String> {
        ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
            var entry=zip.nextEntry
            while(entry!=null) {
                if(entry.name=="xl/worksheets/sheet1.xml") {
                    val doc=DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(ByteArrayInputStream(zip.readBytes()))
                    val cells=doc.getElementsByTagName("c")
                    return (0 until cells.length).associate { i ->
                        val node=cells.item(i) as org.w3c.dom.Element
                        node.getAttribute("r") to node.textContent
                    }
                }
                entry=zip.nextEntry
            }
        }
        error("Missing generated worksheet")
    }
}
