package com.altamam.app.util

import com.altamam.app.model.ImportPreviewResult
import com.altamam.app.model.ImportRowCandidate
import com.altamam.app.model.Shift

/** Pure preview validation; no database, session, or Android dependency. */
internal fun isFourPartName(value: String): Boolean =
        value.trim().split(Regex("\\s+")).count { it.isNotBlank() } >= 4

internal fun planEmployeeImport(rawRows: List<Pair<Int, List<String>>>, existingCodes: Set<String>, existingNames: Set<String>, shiftsByName: Map<String, Shift>, unassignedShiftId: String, ownerId: String, authVersion: Long, sessionId: String = ""): ImportPreviewResult {
    val codeCounts = rawRows.mapNotNull { (_, cols) -> cols.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() } }
        .groupingBy { it }.eachCount()
    val seenNamesInFile = mutableSetOf<String>()
    val valid = mutableListOf<ImportRowCandidate>()
    val rejected = mutableListOf<ImportRowCandidate>()
    val unknownShifts = mutableListOf<ImportRowCandidate>()
    val warnings = mutableListOf<ImportRowCandidate>()

    for ((rowNum, cols) in rawRows) {
        // Expected columns: الرقم | الرقم (ع) | الرتبة | الاسم | الشفت
        // J08: column A is display-only; it is never required or used as an identity.
        val code = cols.getOrNull(1)?.trim() ?: ""
        val rank = cols.getOrNull(2)?.trim() ?: ""
        val name = cols.getOrNull(3)?.trim() ?: ""
        val shiftName = cols.getOrNull(4)?.trim() ?: ""

        val missingFields = mutableListOf<String>()
        if (code.isEmpty()) missingFields.add("الرقم (ع)")
        if (rank.isEmpty()) missingFields.add("الرتبة")
        if (name.isEmpty()) missingFields.add("الاسم")
        if (shiftName.isEmpty()) missingFields.add("الشفت")

        val alreadySeenCode = code.isNotEmpty() && (codeCounts[code] ?: 0) > 1
        val duplicateNameInFile = name.isNotEmpty() && !seenNamesInFile.add(name)
        val dupName = name.isNotEmpty() && (name in existingNames || duplicateNameInFile)
        val nonQuad = name.isNotEmpty() && !isFourPartName(name)
        val rejection: String? = when {
            missingFields.isNotEmpty() -> "حقول ناقصة: ${missingFields.joinToString("، ")}"
            code in existingCodes -> "الرقم (ع) '$code' محجوز في السجل الحالي أو التاريخي"
            alreadySeenCode -> "الرقم (ع) '$code' مكرر داخل ملف Excel"
            nonQuad -> "الاسم ليس رباعيا (أربعة مقاطع على الأقل)"
            else -> null
        }

        val matchedShift = shiftsByName[shiftName]
        val isUnknownShift = rejection == null && matchedShift == null

        val candidate = ImportRowCandidate(
            excelRowNumber = rowNum,
            employeeCode = code,
            rank = rank,
            fullName = name,
            shiftName = shiftName,
            resolvedShiftId = matchedShift?.id ?: unassignedShiftId,
            isUnknownShift = isUnknownShift,
            duplicateNameWarning = dupName,
            nonQuadrupleNameWarning = nonQuad,
            rejectionReason = rejection
        )

        if (rejection != null) {
            rejected.add(candidate)
        } else {
            valid.add(candidate)
            if (isUnknownShift) unknownShifts.add(candidate)
            if (dupName || nonQuad) warnings.add(candidate)
        }
    }

    return ImportPreviewResult(
        totalRows = rawRows.size,
        validNewRows = valid,
        rejectedRows = rejected,
        unknownShiftRows = unknownShifts,
        warningRows = warnings,
        previewOwnerId = ownerId,
        previewAuthVersion = authVersion,
        previewSessionId = sessionId
    )
}
