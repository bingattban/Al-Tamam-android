package com.altamam.app.data.local

import android.database.Cursor
import com.altamam.app.model.*

/** Convert SQLite projections to domain values without opening or modifying a database. */
internal fun cursorToUser(c: Cursor): UserAccount = UserAccount(
    id = c.getString(c.getColumnIndexOrThrow("id")),
    username = c.getString(c.getColumnIndexOrThrow("username")),
    internalEmail = c.getString(c.getColumnIndexOrThrow("internal_email")),
    fullName = c.getString(c.getColumnIndexOrThrow("full_name")),
    role = UserRole.fromDb(c.getString(c.getColumnIndexOrThrow("role"))),
    linkedEmployeeId = c.getColumnIndexOrThrow("linked_employee_id").let { if (c.isNull(it)) null else c.getString(it) },
    isActive = c.getInt(c.getColumnIndexOrThrow("is_active")) == 1,
    isProtectedRoot = c.getInt(c.getColumnIndexOrThrow("is_protected_root")) == 1,
    createdAt = c.getString(c.getColumnIndexOrThrow("created_at")),
    updatedAt = c.getString(c.getColumnIndexOrThrow("updated_at")),
    authVersion = c.getLong(c.getColumnIndexOrThrow("auth_version"))
)

internal fun cursorToEmployee(c: Cursor): Employee = Employee(
    id = c.getString(c.getColumnIndexOrThrow("id")),
    employeeCode = c.getString(c.getColumnIndexOrThrow("employee_code")),
    rank = c.getString(c.getColumnIndexOrThrow("rank")),
    fullName = c.getString(c.getColumnIndexOrThrow("full_name")),
    shiftId = c.getString(c.getColumnIndexOrThrow("shift_id")),
    shiftName = c.getString(c.getColumnIndexOrThrow("shift_name")),
    joinedDate = c.getString(c.getColumnIndexOrThrow("joined_date")),
    isActive = c.getInt(c.getColumnIndexOrThrow("is_active")) == 1,
    removedDate = c.getString(c.getColumnIndexOrThrow("removed_date")),
    importedUnknownShiftName = c.getString(c.getColumnIndexOrThrow("imported_unknown_shift_name")),
    version = c.getInt(c.getColumnIndexOrThrow("version"))
)

internal fun cursorToDailyAttendance(c: Cursor): DailyAttendance = DailyAttendance(
    id = c.getString(c.getColumnIndexOrThrow("id")),
    employeeId = c.getString(c.getColumnIndexOrThrow("employee_id")),
    attendanceDate = c.getString(c.getColumnIndexOrThrow("attendance_date")),
    statusId = c.getString(c.getColumnIndexOrThrow("status_id")),
    sourceType = c.getString(c.getColumnIndexOrThrow("source_type")),
    grantId = c.getString(c.getColumnIndexOrThrow("grant_id")),
    grantScopeType = c.getColumnIndex("grant_scope_type").let { if (it >= 0) c.getString(it) else null },
    pendingOriginType = c.getString(c.getColumnIndexOrThrow("pending_origin_type")),
    reason = c.getString(c.getColumnIndexOrThrow("reason")),
    approvedByUserId = c.getString(c.getColumnIndexOrThrow("approved_by_user_id")),
    approvedByName = c.getString(c.getColumnIndexOrThrow("approved_by_name")),
    approvedAt = c.getString(c.getColumnIndexOrThrow("approved_at")),
    version = c.getInt(c.getColumnIndexOrThrow("version"))
)
