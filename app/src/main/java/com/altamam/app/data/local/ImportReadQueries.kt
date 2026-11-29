package com.altamam.app.data.local

import android.database.sqlite.SQLiteDatabase
import com.altamam.app.model.Shift

internal data class ImportLookupSnapshot(val codes: Set<String>, val names: Set<String>, val shiftsByName: Map<String, Shift>)

/** Reads all preview lookup inputs in the repository-owned snapshot transaction. */
internal fun readImportLookupSnapshot(db: SQLiteDatabase): ImportLookupSnapshot {
    val existingCodes = mutableSetOf<String>()
    db.rawQuery("SELECT employee_code FROM employee_code_registry UNION SELECT employee_code FROM employees", null).use { c ->
        while (c.moveToNext()) existingCodes.add(c.getString(0).trim())
    }
    val existingNames = mutableSetOf<String>()
    db.rawQuery("SELECT TRIM(full_name) FROM employees", null).use { c ->
        while (c.moveToNext()) existingNames.add(c.getString(0).trim())
    }
    val shiftsByName = getAllShiftsInternal(db, includeEmptyUnassigned = true)
        .associateBy { it.name.trim() }

    return ImportLookupSnapshot(existingCodes, existingNames, shiftsByName)
}
