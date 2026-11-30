package com.altamam.app.util

import android.util.Xml
import com.altamam.app.model.MonthlyEmployeeRow
import org.xmlpull.v1.XmlPullParser
import java.io.ByteArrayInputStream
import java.io.BufferedWriter
import java.io.OutputStreamWriter
import java.io.InputStream
import java.io.OutputStream
import java.time.YearMonth
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * Pure-Kotlin, zero-dependency OOXML (.xlsx) reader & writer.
 * Uses the Android XML parser without Apache POI.
 */
class ExcelReadException(message: String) : IllegalArgumentException(message)

object ExcelHelper {
    private val cellReferencePattern = Regex("([A-Za-z]{1,3})([1-9][0-9]{0,6})")
    private const val MAX_CELL_CHARS = 32_767
    private const val MAX_EXPANDED_CHARS = 8 * 1024 * 1024
    private const val MAX_SHARED_STRINGS = 250_000
    private inline fun requireExcel(condition: Boolean, message: () -> String) {
        if (!condition) throw ExcelReadException(message())
    }

    private fun checkCellLength(length: Int) {
        requireExcel(length <= MAX_CELL_CHARS) { "نص خلية Excel يتجاوز الحد المسموح" }
    }

    /**
     * Reads first worksheet of an .xlsx file into (1-based excelRowNumber -> list of column strings).
     * Resolves the first worksheet from workbook relationships and requires the five source headers.
     */
    fun readXlsxRows(inputStream: InputStream, checkAccess: () -> Unit = {}): List<Pair<Int, List<String>>> = try {
        // Never expose arbitrary callback errors or return partially parsed rows.
        val guardedCheck: () -> Unit = {
            try { checkAccess() } catch (_: Exception) {
                throw ExcelReadException("تغيرت صلاحية الوصول إلى ملف Excel؛ أعد اختيار الملف")
            }
        }
        guardedCheck()
        readValidatedXlsxRows(inputStream, guardedCheck).also { guardedCheck() }
    } catch (e: ExcelReadException) {
        // Only explicit validation errors may reach the UI, never arbitrary parser messages.
        throw e
    } catch (_: Exception) {
        throw ExcelReadException("تعذر قراءة ملف Excel؛ تأكد من سلامة الملف وصيغة .xlsx")
    }

    private fun readValidatedXlsxRows(inputStream: InputStream, checkAccess: () -> Unit): List<Pair<Int, List<String>>> {
        val parts = mutableMapOf<String, ByteArray>()
        val seen = mutableSetOf<String>()
        var remaining = 64 * 1024 * 1024
        val buffer = ByteArray(8192)
        try {
            ZipInputStream(inputStream).use { zis ->
                var entry = zis.nextEntry
                while (entry != null) {
                    checkAccess()
                    val name = entry.name
                    requireExcel(seen.add(name) && seen.size <= 1024) { "ملف Excel يحتوي أجزاء مكررة أو كثيرة جدا" }
                    val relevant = name in setOf("xl/workbook.xml", "xl/_rels/workbook.xml.rels", "xl/sharedStrings.xml") ||
                        (name.startsWith("xl/worksheets/") && name.endsWith(".xml"))
                    // Bound all decompressed parts, including ignored ones, not just the selected sheet.
                    val limit = minOf(remaining, 32 * 1024 * 1024)
                    if (relevant) {
                        val bytes = readBoundedZipEntry(zis, limit, checkAccess)
                        remaining -= bytes.size
                        parts[name] = bytes
                    } else {
                        remaining -= drainBoundedZipEntry(zis, limit, buffer, checkAccess)
                    }
                    zis.closeEntry()
                    entry = zis.nextEntry
                }
            }
            checkAccess()
            val workbook = parts["xl/workbook.xml"] ?: throw ExcelReadException("ملف Excel غير صالح (.xlsx)")
            val relations = parts["xl/_rels/workbook.xml.rels"] ?: throw ExcelReadException("علاقات أوراق Excel مفقودة")
            val sheetPath = firstWorksheetPath(workbook, relations, checkAccess)
            val sheetBytes = parts[sheetPath] ?: throw ExcelReadException("ورقة Excel الأولى غير موجودة")
            // Workbook metadata and unused worksheets are no longer needed. Clear and
            // drop them before expanding shared strings or creating row objects.
            val iterator = parts.entries.iterator()
            while (iterator.hasNext()) {
                val part = iterator.next()
                if (part.key != sheetPath && part.key != "xl/sharedStrings.xml") {
                    part.value.fill(0)
                    iterator.remove()
                }
            }
            val sharedStrings = parts["xl/sharedStrings.xml"]?.let { bytes ->
                parseSharedStrings(bytes, checkAccess).also {
                    bytes.fill(0)
                    parts.remove("xl/sharedStrings.xml")
                }
            } ?: emptyList()
            val allRows = parseSheetRows(sheetBytes, sharedStrings, checkAccess)
            sheetBytes.fill(0)
            parts.remove(sheetPath)

            if (allRows.isEmpty()) throw ExcelReadException("ورقة Excel فارغة ولا تحتوي أعمدة الاستيراد")
            // Enforce positional source compatibility before previewing or inserting any person.
            val expected = listOf("الرقم", "الرقم (ع)", "الرتبة", "الاسم", "الشفت")
            val actual = allRows.first().second.take(5).map(::normalizeHeader)
            if (actual != expected.map(::normalizeHeader)) {
                throw ExcelReadException("ترتيب عناوين Excel غير مطابق. يلزم: الرقم | الرقم (ع) | الرتبة | الاسم | الشفت")
            }
            requireExcel(allRows.size > 1) { "ورقة Excel لا تحتوي صفوف أفراد بعد العناوين" }
            return allRows.drop(1)
        } finally {
            buffer.fill(0)
            parts.values.forEach { it.fill(0) }
            parts.clear()
        }
    }

    /** OOXML parts do not need a DTD. Disable processing before input and reject
     * declarations explicitly rather than silently ignoring them in next(). */
    private fun safeXmlParser(bytes: ByteArray, checkAccess: () -> Unit): XmlPullParser {
        checkAccess()
        val parser = Xml.newPullParser()
        parser.setFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL, false)
        parser.setInput(ByteArrayInputStream(bytes), "UTF-8")
        // nextToken exposes DOCDECL, unlike next(). Stop at the root so normal
        // entity escaping and comments remain supported by the existing reader.
        var events = 0
        while (parser.eventType != XmlPullParser.START_TAG) {
            if (events++ % 128 == 0) checkAccess()
            requireExcel(parser.eventType != XmlPullParser.DOCDECL) { "تعريفات DTD غير مسموحة في ملف Excel" }
            requireExcel(parser.eventType != XmlPullParser.END_DOCUMENT) { "جزء XML فارغ في ملف Excel" }
            parser.nextToken()
        }
        return parser
    }

    private fun firstWorksheetPath(workbook: ByteArray, relations: ByteArray, checkAccess: () -> Unit): String {
        val parser = safeXmlParser(workbook, checkAccess)
        var firstId: String? = null
        var events = 0
        while (parser.eventType != XmlPullParser.END_DOCUMENT) {
            if (events++ % 128 == 0) checkAccess()
            if (parser.eventType == XmlPullParser.START_TAG && parser.name == "sheet") {
                firstId = parser.getAttributeValue("http://schemas.openxmlformats.org/officeDocument/2006/relationships", "id")
                    ?: parser.getAttributeValue(null, "r:id")
                break
            }
            parser.next()
        }
        requireExcel(!firstId.isNullOrBlank()) { "تعذر تحديد ورقة Excel الأولى" }
        val rel = safeXmlParser(relations, checkAccess)
        while (rel.eventType != XmlPullParser.END_DOCUMENT) {
            if (events++ % 128 == 0) checkAccess()
            if (rel.eventType == XmlPullParser.START_TAG && rel.name == "Relationship" && rel.getAttributeValue(null, "Id") == firstId) {
                val target = rel.getAttributeValue(null, "Target").orEmpty()
                requireExcel(rel.getAttributeValue(null, "TargetMode") != "External" &&
                    rel.getAttributeValue(null, "Type").orEmpty().endsWith("/worksheet")) { "الورقة الأولى ليست ورقة بيانات محلية" }
                val path = if (target.startsWith('/')) target.removePrefix("/") else "xl/$target"
                requireExcel(path.matches(Regex("xl/worksheets/[A-Za-z0-9_.-]+[.]xml"))) { "مسار ورقة Excel غير مدعوم" }
                return path
            }
            rel.next()
        }
        throw ExcelReadException("علاقة ورقة Excel الأولى مفقودة")
    }

    private fun normalizeHeader(value: String): String =
        value.trim().replace(Regex("\\s+"), " ").replace("（", "(").replace("）", ")")

    private fun zipLimitError() = ExcelReadException("حجم بيانات ملف Excel أكبر من الحد الآمن للمعالجة؛ قسّم الملف إلى أجزاء")

    private fun readBoundedZipEntry(input: ZipInputStream, maxBytes: Int, checkAccess: () -> Unit): ByteArray =
        // Reuse bounded fixed-size chunks; no geometrically growing ByteArrayOutputStream.
        // The reader clears its chunks and scratch buffer on both success and failure.
        GuardedFileTransfer.readBounded(input, maxBytes, ::zipLimitError, checkAccess)

    // Ignored ZIP parts still consume the same decompression budget, without retaining their bytes.
    private fun drainBoundedZipEntry(input: ZipInputStream, maxBytes: Int, buffer: ByteArray, checkAccess: () -> Unit): Int {
        var total = 0
        var nextCheckpoint = 0
        while (true) {
            if (total >= nextCheckpoint) {
                checkAccess()
                nextCheckpoint = total + 64 * 1024
            }
            val count = input.read(buffer)
            if (count == -1) break
            requireExcel(count > 0 && count <= buffer.size) { "تعذرت متابعة فك ضغط ملف Excel" }
            if (count > maxBytes - total) throw zipLimitError()
            total += count
        }
        checkAccess()
        return total
    }

    /** rPh is a display-only pronunciation hint, not part of the cell value. */
    private fun skipPhoneticRun(parser: XmlPullParser, checkAccess: () -> Unit) {
        var depth = 1
        var events = 0
        while (depth > 0) {
            if (events++ % 128 == 0) checkAccess()
            when (parser.nextToken()) {
                XmlPullParser.START_TAG -> depth++
                XmlPullParser.END_TAG -> depth--
                XmlPullParser.END_DOCUMENT, XmlPullParser.DOCDECL ->
                    throw ExcelReadException("تعليق نطق غير صالح في ملف Excel")
            }
        }
    }

    private fun parseSharedStrings(xmlBytes: ByteArray, checkAccess: () -> Unit): List<String> {
        val list = mutableListOf<String>()
        val parser = safeXmlParser(xmlBytes, checkAccess)
        var inSi = false
        var totalChars = 0
        val sb = StringBuilder()
        var event = parser.eventType
        var events = 0
        while (event != XmlPullParser.END_DOCUMENT) {
            if (events++ % 128 == 0) checkAccess()
            when (event) {
                XmlPullParser.START_TAG -> {
                    if (parser.name == "si") {
                        requireExcel(!inSi) { "تداخل غير صالح في النصوص المشتركة في Excel" }
                        inSi = true
                        sb.clear()
                    } else if (inSi && parser.name == "rPh") {
                        skipPhoneticRun(parser, checkAccess)
                    } else if (inSi && parser.name == "t") {
                        val text = parser.nextText()
                        checkCellLength(sb.length + text.length)
                        sb.append(text)
                    }
                }
                XmlPullParser.END_TAG -> {
                    if (parser.name == "si") {
                        inSi = false
                        requireExcel(list.size < MAX_SHARED_STRINGS && sb.length <= MAX_EXPANDED_CHARS - totalChars) {
                            "جدول النصوص المشتركة في Excel يتجاوز الحد الآمن للمعالجة"
                        }
                        totalChars += sb.length
                        list.add(sb.toString())
                    }
                }
            }
            event = parser.next()
        }
        checkAccess()
        return list
    }

    private fun parseSheetRows(xmlBytes: ByteArray, sharedStrings: List<String>, checkAccess: () -> Unit): List<Pair<Int, List<String>>> {
        val rows = mutableListOf<Pair<Int, List<String>>>()
        val parser = safeXmlParser(xmlBytes, checkAccess)

        var currentRowNum = 0
        var currentCells = mutableMapOf<Int, String>()
        var cellColIndex = 0
        var cellType = ""
        var inCell = false
        var inRow = false
        var previousRowNum = 0
        val seenColumns = mutableSetOf<Int>()
        var expandedChars = 0
        val inlineText = StringBuilder()
        var hasValue = false

        var event = parser.eventType
        var events = 0
        while (event != XmlPullParser.END_DOCUMENT) {
            if (events++ % 128 == 0) checkAccess()
            when (event) {
                XmlPullParser.START_TAG -> {
                    when (parser.name) {
                        "row" -> {
                            requireExcel(!inRow && !inCell) { "تداخل صفوف غير صالح في Excel" }
                            inRow = true
                            val rowRef = parser.getAttributeValue(null, "r")
                            currentRowNum = if (rowRef == null) previousRowNum + 1 else rowRef.toIntOrNull()
                                ?: throw ExcelReadException("رقم صف Excel غير صالح")
                            requireExcel(currentRowNum in 1..1048576 && currentRowNum > previousRowNum) { "صف Excel مكرر أو غير مرتب" }
                            previousRowNum = currentRowNum
                            currentCells = mutableMapOf()
                            seenColumns.clear()
                            cellColIndex = 0
                        }
                        "c" -> {
                            requireExcel(inRow && !inCell) { "تداخل خلايا غير صالح في Excel" }
                            inCell = true
                            inlineText.clear()
                            hasValue = false
                            val ref = parser.getAttributeValue(null, "r")
                            cellColIndex = if (ref != null) columnIndexFromRef(ref, currentRowNum) else cellColIndex
                            requireExcel(cellColIndex in 0..16383 && seenColumns.add(cellColIndex)) { "خلية Excel مكررة أو غير صالحة" }
                            cellType = parser.getAttributeValue(null, "t") ?: ""
                        }
                        "f" -> if (inCell && cellColIndex < 5) throw ExcelReadException("صيغة حسابية في صف $currentRowNum؛ حوّل الخلايا إلى قيم ثابتة قبل الاستيراد")
                        "v" -> {
                            if (inCell && cellColIndex < 5) {
                                requireExcel(!hasValue && inlineText.isEmpty()) { "قيم متعددة في خلية Excel في صف $currentRowNum" }
                                hasValue = true
                                val raw = parser.nextText()
                                checkCellLength(raw.length)
                                val value = when (cellType) {
                                    "s" -> raw.toIntOrNull()?.let { sharedStrings.getOrNull(it) }
                                        ?: throw ExcelReadException("مرجع نص Excel غير صالح في صف $currentRowNum")
                                    "", "n" -> if (cellColIndex == 1) numericEmployeeCode(raw, currentRowNum) else cleanNumericString(raw)
                                    "inlineStr", "str" -> raw
                                    else -> if (cellColIndex < 5) throw ExcelReadException("نوع خلية غير مدعوم في صف $currentRowNum") else raw
                                }
                                checkCellLength(value.length)
                                currentCells[cellColIndex] = value
                            }
                        }
                        "rPh" -> if (inCell && cellType == "inlineStr") skipPhoneticRun(parser, checkAccess)
                        "t" -> {
                            if (inCell && cellColIndex < 5 && cellType == "inlineStr") {
                                requireExcel(!hasValue) { "قيم متعددة في خلية Excel في صف $currentRowNum" }
                                val text = parser.nextText()
                                checkCellLength(inlineText.length + text.length)
                                inlineText.append(text)
                            }
                        }
                    }
                }
                XmlPullParser.END_TAG -> {
                    when (parser.name) {
                        "c" -> {
                            if (inCell && cellColIndex < 5 && inlineText.isNotEmpty()) {
                                currentCells[cellColIndex] = inlineText.toString()
                            }
                            inCell = false
                            cellColIndex++
                        }
                        "row" -> {
                            requireExcel(inRow && !inCell) { "صف Excel غير صالح" }
                            inRow = false
                            if (currentCells.isNotEmpty()) {
                                // Count repeated shared strings after resolution, before allocating trimmed copies.
                                val rowChars = currentCells.values.sumOf { it.length }
                                requireExcel(rowChars <= MAX_EXPANDED_CHARS - expandedChars) {
                                    "نصوص صفوف Excel تتجاوز الحد الآمن للمعالجة؛ قسّم الملف"
                                }
                                expandedChars += rowChars
                                val list = (0..4).map { currentCells[it]?.trim() ?: "" }
                                if (list.any { it.isNotEmpty() }) {
                                    requireExcel(rows.size < 20_001) { "عدد صفوف Excel يتجاوز 20000 فرد؛ قسّم الملف" }
                                    rows.add(currentRowNum to list)
                                }
                            }
                        }
                    }
                }
            }
            event = parser.next()
        }
        checkAccess()
        return rows
    }

    private fun columnIndexFromRef(ref: String, row: Int): Int {
        val match = cellReferencePattern.matchEntire(ref)
            ?: throw ExcelReadException("مرجع خلية Excel غير صالح")
        requireExcel(match.groupValues[2].toInt() == row) { "مرجع خلية Excel لا يطابق الصف" }
        var col = 0
        for (ch in match.groupValues[1].uppercase()) col = col * 26 + (ch - 'A' + 1)
        return col - 1
    }

    private fun numericEmployeeCode(raw: String, row: Int): String {
        // Excel numeric cells cannot reliably preserve more than 15 significant digits.
        // Text identifiers, including leading zeroes, bypass this conversion entirely.
        val value = raw.trim()
        if (value.isEmpty()) return ""
        val numeric = value.toBigDecimalOrNull()?.stripTrailingZeros()
            ?: throw ExcelReadException("الرقم الإداري في صف $row غير محفوظ بدقة؛ احفظه كنص في Excel ثم أعد الاستيراد")
        requireExcel(numeric.scale() <= 0 && numeric.precision().toLong() - numeric.scale().toLong() <= 15) {
            "الرقم الإداري في صف $row غير محفوظ بدقة؛ احفظه كنص في Excel ثم أعد الاستيراد"
        }
        return numeric.toPlainString()
    }

    private fun cleanNumericString(raw: String): String {
        val trimmed = raw.trim()
        // Convert "1001.0" to "1001" for employee codes stored as Excel numbers
        return if (trimmed.endsWith(".0") && trimmed.dropLast(2).all { it.isDigit() || it == '-' }) {
            trimmed.dropLast(2)
        } else trimmed
    }

    /**
     * Exports Monthly Roster to a real Arabic RTL .xlsx spreadsheet matching the exact visible rows & columns.
     */
    fun exportMonthlyRosterToXlsx(
        outputStream: OutputStream,
        yearMonth: YearMonth,
        rows: List<MonthlyEmployeeRow>,
        shiftFilterLabel: String,
        checkAccess: () -> Unit
    ) {
        checkAccess()
        val daysInMonth = yearMonth.lengthOfMonth()
        // Preserve custom status colors as of each recorded date, not only today's palette.
        val colors = linkedSetOf<Pair<String, String>>()
        rows.forEachIndexed { index, row ->
            if (index % 16 == 0) checkAccess()
            row.dayStatuses.values.forEach { status ->
                colors.add(statusPalette(status))
            }
        }
        val customPalette = colors.toList()
        checkAccess()
        val customStyleIndices = customPalette.withIndex().associate { (index, colors) -> colors to (3 + index) }
        val stylesXml = buildStatusStyles(customPalette)

        ZipOutputStream(outputStream).use { zos ->
            writeZipEntry(zos, "[Content_Types].xml", CONTENT_TYPES_XML)
            writeZipEntry(zos, "_rels/.rels", ROOT_RELS_XML)
            writeZipEntry(zos, "xl/workbook.xml", WORKBOOK_XML)
            writeZipEntry(zos, "xl/_rels/workbook.xml.rels", WORKBOOK_RELS_XML)
            writeZipEntry(zos, "xl/styles.xml", stylesXml)
            zos.putNextEntry(ZipEntry("xl/worksheets/sheet1.xml"))
            // Stream XML directly into the ZIP; do not retain a full worksheet String and UTF-8 byte array.
            val writer = BufferedWriter(OutputStreamWriter(zos, Charsets.UTF_8))
            writeMonthlySheetXml(writer, yearMonth, daysInMonth, rows, shiftFilterLabel, customStyleIndices, checkAccess)
            checkAccess()
            writer.flush()
            zos.closeEntry()
        }
        checkAccess()
    }

    private fun writeMonthlySheetXml(
        sb: Appendable,
        yearMonth: YearMonth,
        daysInMonth: Int,
        rows: List<MonthlyEmployeeRow>,
        shiftFilterLabel: String,
        customStyleIndices: Map<Pair<String, String>, Int>,
        checkAccess: () -> Unit
    ) {
        val columns = (0 until 5 + daysInMonth).map(::colLetter)
        sb.append("""<?xml version="1.0" encoding="UTF-8" standalone="yes"?>""")
        sb.append("""<worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">""")
        sb.append("""<sheetViews><sheetView workbookViewId="0" rightToLeft="1" showGridLines="1"><pane xSplit="5" ySplit="1" topLeftCell="F2" activePane="bottomRight" state="frozen"/></sheetView></sheetViews>""")
        sb.append("""<sheetFormatPr defaultRowHeight="16.25"/><cols>""")
        listOf(6, 13, 12, 32, 15).forEachIndexed { index, width ->
            sb.append("""<col min="${index + 1}" max="${index + 1}" width="$width" customWidth="1"/>""")
        }
        sb.append("""<col min="6" max="${5 + daysInMonth}" width="5.5" customWidth="1"/></cols><sheetData>""")
        // Match reference: headings are the first row; metadata follows the roster.
        sb.append("""<row r="1">""")
        val fixedHeaders = listOf("الرقم", "الرقم (ع)", "الرتبة", "الاسم", "الشفت")
        fixedHeaders.forEachIndexed { idx, h ->
            sb.append(inlineCell("${columns[idx]}1", h, style = 1))
        }
        for (d in 1..daysInMonth) {
            sb.append(numberCell("${columns[4 + d]}1", d, style = 1))
        }
        sb.append("</row>")

        // Data Rows
        rows.forEachIndexed { index, row ->
            if (index % 16 == 0) checkAccess()
            val rNum = index + 2
            sb.append("""<row r="$rNum">""")
            sb.append(numberCell("${columns[0]}$rNum", index + 1, style = 1))
            sb.append(inlineCell("${columns[1]}$rNum", row.employeeCode, style = 2))
            sb.append(inlineCell("${columns[2]}$rNum", row.rank, style = 2))
            sb.append(inlineCell("${columns[3]}$rNum", row.fullName, style = 2))
            sb.append(inlineCell("${columns[4]}$rNum", row.shiftName, style = 2))
            for (d in 1..daysInMonth) {
                val st = row.dayStatuses[d]
                val sym = row.daySymbol(d)
                val styleIdx = if (st == null) 2 else customStyleIndices[statusPalette(st)] ?: 2
                sb.append(inlineCell("${columns[4 + d]}$rNum", sym, style = styleIdx))
            }
            sb.append("</row>")
        }

        val metadataRow = rows.size + 2
        val title = "كشف التمام الشهري — ${DateUtils.formatYearMonthArabic(yearMonth)} — الشفت: $shiftFilterLabel — (·) في شفت آخر، (!) سجل ناقص، (…) يوم مستقبلي بلا اعتماد، (-) خارج فترة القوة"
        sb.append("""<row r="$metadataRow">${inlineCell("A$metadataRow", title, style = 2)}</row></sheetData>""")
        sb.append("""<mergeCells count="1"><mergeCell ref="A$metadataRow:${columns.last()}$metadataRow"/></mergeCells>""")
        sb.append("""<pageMargins left="0.3" right="0.3" top="0.4" bottom="0.4" header="0.2" footer="0.2"/><pageSetup paperSize="9" orientation="landscape"/></worksheet>""")
    }

    private fun normalizeRgb(color: Int): String = color.toUInt().toString(16).uppercase().padStart(8, '0')

    private fun statusPalette(status: com.altamam.app.model.AttendanceStatus): Pair<String, String> {
        val style = PdfStatusStyle.from(status)
        return normalizeRgb(style.background) to normalizeRgb(style.foreground)
    }

    private fun buildStatusStyles(customPalette: List<Pair<String, String>>): String {
        val fontExtras = customPalette.joinToString("") { (_, fg) ->
            """<font><b/><sz val="11"/><color rgb="$fg"/><name val="Arial"/></font>"""
        }
        val fillExtras = customPalette.joinToString("") { (bg, _) ->
            """<fill><patternFill patternType="solid"><fgColor rgb="$bg"/><bgColor indexed="64"/></patternFill></fill>"""
        }
        val formatExtras = customPalette.indices.joinToString("") { i ->
            """<xf numFmtId="0" fontId="${i + 2}" fillId="${i + 3}" borderId="1" xfId="0" applyFont="1" applyFill="1" applyBorder="1" applyAlignment="1"><alignment horizontal="center" vertical="center" readingOrder="2"/></xf>"""
        }
        return STYLES_XML
            .replace("<fonts count=\"2\">", "<fonts count=\"${customPalette.size + 2}\">")
            .replace("</fonts>", "$fontExtras</fonts>")
            .replace("<fills count=\"3\">", "<fills count=\"${customPalette.size + 3}\">")
            .replace("</fills>", "$fillExtras</fills>")
            .replace("<cellXfs count=\"3\">", "<cellXfs count=\"${customPalette.size + 3}\">")
            .replace("</cellXfs>", "$formatExtras</cellXfs>")
    }

    private fun numberCell(ref: String, value: Int, style: Int): String =
        """<c r="$ref" s="$style"><v>$value</v></c>"""

    private fun inlineCell(ref: String, value: String, style: Int): String {
        val esc = escapeXml(value)
        return """<c r="$ref" t="inlineStr" s="$style"><is><t xml:space="preserve">$esc</t></is></c>"""
    }

    private fun escapeXml(s: String): String {
        checkCellLength(s.length)
        // Ordinary roster cells need no escaped copy. Allocate a builder only
        // for XML entities, and copy unchanged spans in a single pass.
        var escaped: StringBuilder? = null
        var copiedUntil = 0
        var offset = 0
        while (offset < s.length) {
            val cp = Character.codePointAt(s, offset)
            require(cp == 9 || cp == 10 || cp == 13 || cp in 0x20..0xD7FF ||
                cp in 0xE000..0xFFFD || cp in 0x10000..0x10FFFF) {
                "تعذر تصدير Excel: توجد محارف غير صالحة في البيانات"
            }
            val entity = when (cp) {
                38 -> "&amp;"
                60 -> "&lt;"
                62 -> "&gt;"
                34 -> "&quot;"
                39 -> "&apos;"
                13 -> "&#13;" // XML parsers otherwise normalize carriage returns.
                else -> null
            }
            val next = offset + Character.charCount(cp)
            if (entity != null) {
                val builder = escaped ?: StringBuilder(s.length).also { escaped = it }
                builder.append(s, copiedUntil, offset).append(entity)
                copiedUntil = next
            }
            offset = next
        }
        return escaped?.append(s, copiedUntil, s.length)?.toString() ?: s
    }

    private fun colLetter(zeroBasedIndex: Int): String {
        var n = zeroBasedIndex + 1
        val sb = StringBuilder()
        while (n > 0) {
            val rem = (n - 1) % 26
            sb.append(('A'.code + rem).toChar())
            n = (n - 1) / 26
        }
        return sb.reverse().toString()
    }

    private fun writeZipEntry(zos: ZipOutputStream, name: String, content: String) {
        zos.putNextEntry(ZipEntry(name))
        zos.write(content.toByteArray(Charsets.UTF_8))
        zos.closeEntry()
    }

    private const val CONTENT_TYPES_XML = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">
  <Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>
  <Default Extension="xml" ContentType="application/xml"/>
  <Override PartName="/xl/workbook.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml"/>
  <Override PartName="/xl/worksheets/sheet1.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml"/>
  <Override PartName="/xl/styles.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.styles+xml"/>
</Types>"""

    private const val ROOT_RELS_XML = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
  <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="xl/workbook.xml"/>
</Relationships>"""

    private const val WORKBOOK_XML = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<workbook xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships">
  <sheets><sheet name="التمام الشهري" sheetId="1" r:id="rId1"/></sheets>
</workbook>"""

    private const val WORKBOOK_RELS_XML = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
  <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet" Target="worksheets/sheet1.xml"/>
  <Relationship Id="rId2" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/styles" Target="styles.xml"/>
</Relationships>"""

    // Reference roster: green headings, black thin grid, dynamic status styles.
    private const val STYLES_XML = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<styleSheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">
  <fonts count="2">
    <font><sz val="11"/><color rgb="FF000000"/><name val="Arial"/></font>
    <font><b/><sz val="11"/><color rgb="FF000000"/><name val="Arial"/></font>
  </fonts>
  <fills count="3">
    <fill><patternFill patternType="none"/></fill>
    <fill><patternFill patternType="gray125"/></fill>
    <fill><patternFill patternType="solid"><fgColor rgb="FFCCFECC"/><bgColor indexed="64"/></patternFill></fill>
  </fills>
  <borders count="2"><border><left/><right/><top/><bottom/><diagonal/></border><border><left style="thin"><color rgb="FF000000"/></left><right style="thin"><color rgb="FF000000"/></right><top style="thin"><color rgb="FF000000"/></top><bottom style="thin"><color rgb="FF000000"/></bottom><diagonal/></border></borders>
  <cellStyleXfs count="1"><xf numFmtId="0" fontId="0" fillId="0" borderId="0"/></cellStyleXfs>
  <cellXfs count="3">
    <xf numFmtId="0" fontId="0" fillId="0" borderId="0" xfId="0"/>
    <xf numFmtId="0" fontId="1" fillId="2" borderId="1" xfId="0" applyFont="1" applyFill="1" applyBorder="1" applyAlignment="1"><alignment horizontal="center" vertical="center" readingOrder="2"/></xf>
    <xf numFmtId="0" fontId="0" fillId="0" borderId="1" xfId="0" applyBorder="1" applyAlignment="1"><alignment horizontal="center" vertical="center" readingOrder="2"/></xf>
  </cellXfs>
  <cellStyles count="1"><cellStyle name="Normal" xfId="0" builtinId="0"/></cellStyles>
</styleSheet>"""
}
