package com.altamam.app.data.local

import android.database.sqlite.SQLiteDatabase

/** Isolated SQLite change-capture prototype, NOT installed in the V7 application database.
 * Captures dirty keys, not payloads, permissions, or remote operation IDs. The caller must
 * reconcile identities, a consistent local snapshot and a verified remote baseline before use.
 * Deletion/key changes require explicit review, including delete followed by reinsert.
 */
internal object AttendanceChangeJournalPreflight {
    private val schema = listOf(
        """CREATE TABLE attendance_sync_dirty_preflight (
            employee_id TEXT NOT NULL, attendance_date TEXT NOT NULL,
            generation TEXT NOT NULL CHECK(length(generation) = 32),
            needs_review INTEGER NOT NULL CHECK(needs_review IN (0,1)),
            PRIMARY KEY(employee_id, attendance_date)
        )""",
        """CREATE TRIGGER attendance_sync_dirty_insert_preflight AFTER INSERT ON daily_attendance BEGIN
            UPDATE attendance_sync_dirty_preflight SET generation = lower(hex(randomblob(16)))
                WHERE employee_id = NEW.employee_id AND attendance_date = NEW.attendance_date;
            INSERT INTO attendance_sync_dirty_preflight(employee_id, attendance_date, generation, needs_review)
                SELECT NEW.employee_id, NEW.attendance_date, lower(hex(randomblob(16))), 0
                WHERE NOT EXISTS (SELECT 1 FROM attendance_sync_dirty_preflight
                    WHERE employee_id = NEW.employee_id AND attendance_date = NEW.attendance_date);
        END""",
        """CREATE TRIGGER attendance_sync_dirty_update_preflight AFTER UPDATE ON daily_attendance BEGIN
            UPDATE attendance_sync_dirty_preflight SET generation = lower(hex(randomblob(16))),
                needs_review = CASE WHEN OLD.employee_id != NEW.employee_id OR OLD.attendance_date != NEW.attendance_date
                    THEN 1 ELSE needs_review END
                WHERE employee_id = NEW.employee_id AND attendance_date = NEW.attendance_date;
            INSERT INTO attendance_sync_dirty_preflight(employee_id, attendance_date, generation, needs_review)
                SELECT NEW.employee_id, NEW.attendance_date, lower(hex(randomblob(16))),
                    CASE WHEN OLD.employee_id != NEW.employee_id OR OLD.attendance_date != NEW.attendance_date THEN 1 ELSE 0 END
                WHERE NOT EXISTS (SELECT 1 FROM attendance_sync_dirty_preflight
                    WHERE employee_id = NEW.employee_id AND attendance_date = NEW.attendance_date);
            UPDATE attendance_sync_dirty_preflight SET generation = lower(hex(randomblob(16))), needs_review = 1
                WHERE employee_id = OLD.employee_id AND attendance_date = OLD.attendance_date
                    AND (OLD.employee_id != NEW.employee_id OR OLD.attendance_date != NEW.attendance_date);
            INSERT INTO attendance_sync_dirty_preflight(employee_id, attendance_date, generation, needs_review)
                SELECT OLD.employee_id, OLD.attendance_date, lower(hex(randomblob(16))), 1
                WHERE (OLD.employee_id != NEW.employee_id OR OLD.attendance_date != NEW.attendance_date)
                    AND NOT EXISTS (SELECT 1 FROM attendance_sync_dirty_preflight
                        WHERE employee_id = OLD.employee_id AND attendance_date = OLD.attendance_date);
        END""",
        """CREATE TRIGGER attendance_sync_dirty_delete_preflight AFTER DELETE ON daily_attendance BEGIN
            UPDATE attendance_sync_dirty_preflight SET generation = lower(hex(randomblob(16))), needs_review = 1
                WHERE employee_id = OLD.employee_id AND attendance_date = OLD.attendance_date;
            INSERT INTO attendance_sync_dirty_preflight(employee_id, attendance_date, generation, needs_review)
                SELECT OLD.employee_id, OLD.attendance_date, lower(hex(randomblob(16))), 1
                WHERE NOT EXISTS (SELECT 1 FROM attendance_sync_dirty_preflight
                    WHERE employee_id = OLD.employee_id AND attendance_date = OLD.attendance_date);
        END"""
    )
    internal const val MATCH_GENERATION = "employee_id = ? AND attendance_date = ? AND generation = ? AND needs_review = 0"
    internal const val READ_BATCH = "SELECT employee_id, attendance_date, generation, needs_review FROM attendance_sync_dirty_preflight WHERE needs_review = ? ORDER BY employee_id, attendance_date LIMIT ?"

    class Marker(val employeeId: String, val date: String, val generation: String, val needsReview: Boolean) {
        init { require(generation.length == 32 && generation.all { it in '0'..'9' || it in 'a'..'f' }) }
        override fun toString() = "AttendanceDirtyMarker(redacted)"
    }

    /** Use only in an isolated fixture. Existing rows need a separately approved initial reconciliation.
     * Recursive triggers must remain enabled on every future connection to capture implicit REPLACE deletions.
     * The caller owns the transaction and must roll it back on failure.
     */
    fun installForPreflight(db: SQLiteDatabase) {
        check(db.inTransaction())
        db.rawQuery("PRAGMA recursive_triggers", null).use { check(it.moveToFirst() && it.getInt(0) == 1) }
        schema.forEach { db.execSQL(it) }
    }

    fun readBatch(db: SQLiteDatabase, review: Boolean, limit: Int): List<Marker> {
        require(limit in 1..256)
        check(db.inTransaction()) // future caller must read the matching local payload in this same snapshot
        return db.rawQuery(READ_BATCH, arrayOf(if (review) "1" else "0", limit.toString())).use { c ->
            buildList { while (c.moveToNext()) add(Marker(c.getString(0), c.getString(1), c.getString(2), c.getInt(3) == 1)) }
        }
    }

    /** Only after a verified baseline is persisted in the SAME caller-owned transaction.
     * A stale generation or review marker is never removed. Not a remote acknowledgement API.
     */
    fun removeAfterVerifiedBaseline(db: SQLiteDatabase, marker: Marker): Boolean {
        check(db.inTransaction())
        if (marker.needsReview) return false
        return db.delete("attendance_sync_dirty_preflight", MATCH_GENERATION,
            arrayOf(marker.employeeId, marker.date, marker.generation)) == 1
    }
}
