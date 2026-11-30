import com.altamam.app.model.*
import com.altamam.app.security.CloudMigrationPreflight as P
import java.util.UUID

fun main() {
    val shift = Shift("shift-unassigned", "غير محدد")
    val status = AttendanceStatus("status-present", "present", "موجود", "م", "#1565C0")
    val employee = Employee("e1", "0007", "rank", "name", shift.id, joinedDate="2024-02-29")
    val grant = LeavePermissionGrant("g1", "leave", "individual", null, null, "2024-03-01", "2024-03-02", "", "actor", "t")
    val history = EmployeeHistoryRecord("h1", employee.id, "2024-02-29", "0006", "name", "rank", shift.id, shift.name, "actor", "t")
    val statusHistory = StatusHistoryRecord("sh1", status.id, "2024-02-29", status.name, status.symbol, status.colorHex, "t")
    val attendance = DailyAttendance("a1", employee.id, "2024-03-01", status.id, "manual", grant.id, null, null, null, "actor", "actor", "t", 2)
    val source = P.Snapshot(listOf(shift), listOf(status), listOf(employee), listOf(grant), listOf(history), listOf(statusHistory), listOf(attendance),
        listOf(P.ReservedCode("0007", employee.id), P.ReservedCode("0006", employee.id), P.ReservedCode("0005", employee.id)))
    val mapping = listOf(P.Entity.SHIFT to shift.id, P.Entity.STATUS to status.id, P.Entity.EMPLOYEE to employee.id, P.Entity.GRANT to grant.id)
        .mapIndexed { i, (entity, id) -> P.Mapping(entity, id, UUID(1, i.toLong())) }
    var count = 0
    fun test(name: String, block: () -> Unit) { block(); count++; println("PASS: $name") }
    fun has(area: String, issue: P.Issue, s: P.Snapshot = source, m: List<P.Mapping> = mapping) =
        P.inspect(s,m).any { it.area == area && it.issue == issue }
    test("non-UUID local keys and historical reservations map without loss") { check(P.inspect(source,mapping).isEmpty()) }
    test("missing and unknown plan rows") {
        check(has("SHIFT",P.Issue.MISSING_MAPPING,m=mapping.drop(1)))
        check(has("STATUS",P.Issue.UNKNOWN_MAPPING,m=mapping+mapping[1].copy(localId="unknown")))
    }
    test("duplicated source and destination IDs and nil UUID") {
        check(has("EMPLOYEE",P.Issue.DUPLICATE_SOURCE_ID,s=source.copy(employees=listOf(employee,employee))))
        check(has("SHIFT",P.Issue.DUPLICATE_MAPPING,m=mapping+mapping[0]))
        val other = shift.copy(id="shift-other")
        check(has("SHIFT",P.Issue.DUPLICATE_CLOUD_ID,s=source.copy(shifts=listOf(shift,other)),m=mapping+mapping[0].copy(localId=other.id)))
        check(has("SHIFT",P.Issue.INVALID_CLOUD_ID,m=listOf(mapping[0].copy(cloudId=UUID(0,0)))+mapping.drop(1)))
    }
    test("historic codes cannot be lost or reassigned") {
        check(has("EMPLOYEE_HISTORY",P.Issue.MISSING_RESERVED_CODE,s=source.copy(reservedCodes=source.reservedCodes.filter { it.code!="0006" })))
        check(has("EMPLOYEE",P.Issue.RESERVED_CODE_OWNER_MISMATCH,s=source.copy(reservedCodes=source.reservedCodes.map { if(it.code=="0007") it.copy(employeeId="e2") else it })))
        check(has("REGISTRY",P.Issue.DUPLICATE_RESERVED_CODE,s=source.copy(reservedCodes=source.reservedCodes+source.reservedCodes[0])))
        check(has("REGISTRY",P.Issue.MISSING_REFERENCE,s=source.copy(reservedCodes=source.reservedCodes+P.ReservedCode("0004","unknown"))))
    }
    test("leading zero codes remain distinct") {
        check(has("EMPLOYEE",P.Issue.MISSING_RESERVED_CODE,s=source.copy(reservedCodes=source.reservedCodes.map { if(it.code=="0007") it.copy(code="7") else it })))
    }
    test("broken historical and daily references") {
        check(has("EMPLOYEE_HISTORY",P.Issue.MISSING_REFERENCE,s=source.copy(employeeHistory=listOf(history.copy(shiftId="unknown")))))
        check(has("STATUS_HISTORY",P.Issue.MISSING_REFERENCE,s=source.copy(statusHistory=listOf(statusHistory.copy(statusId="unknown")))))
        check(has("ATTENDANCE",P.Issue.MISSING_REFERENCE,s=source.copy(attendance=listOf(attendance.copy(grantId="unknown")))))
    }
    test("invalid dates, duplicate day, invalid versions") {
        for (date in listOf("0000-01-01", "2023-02-29", "2024-2-29", "2024-04-31"))
            check(has("ATTENDANCE",P.Issue.INVALID_DATE,s=source.copy(attendance=listOf(attendance.copy(attendanceDate=date)))))
        check(has("ATTENDANCE",P.Issue.DUPLICATE_ATTENDANCE_DAY,s=source.copy(attendance=listOf(attendance,attendance.copy(id="a2")))))
        check(has("ATTENDANCE",P.Issue.INVALID_REVISION,s=source.copy(attendance=listOf(attendance.copy(version=0)))))
        check(has("GRANT",P.Issue.INVALID_DATE,s=source.copy(grants=listOf(grant.copy(endDate="2024-01-01")))))
    }
    test("malformed colors and redacted diagnostics") {
        val f=P.inspect(source.copy(statusHistory=listOf(statusHistory.copy(colorHex="PRIVATE"))),mapping)
        check(f == listOf(P.Finding("STATUS_HISTORY",P.Issue.INVALID_COLOR,1)))
        check(!f.toString().contains("PRIVATE"))
    }
    println("$count cloud migration preflight groups passed")
}
