package com.altamam.app.util

import android.content.Context
import android.graphics.Color
import android.graphics.Paint
import android.graphics.pdf.PdfDocument
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import com.altamam.app.model.EmployeePeriodReport
import java.io.OutputStream
import java.io.BufferedOutputStream

/**
 * Native Android PdfDocument Arabic RTL report exporter.
 * Uses the bundled Cairo / Tajawal Arabic TTF fonts and Android's StaticLayout for crisp Arabic shaping.
 */
object PdfReportExporter {

    private const val PAGE_WIDTH = 842
    private const val PAGE_HEIGHT = 595
    private const val MARGIN = 36

    fun exportReportsToPdf(
        context: Context,
        outputStream: OutputStream,
        reports: List<EmployeePeriodReport>,
        creatorName: String,
        checkAccess: () -> Unit
    ) {
        checkAccess()
        val (regularFont, boldFont) = FontHelper.getReportTypefaces(context)

        val document = PdfDocument()
        var openPage: PdfDocument.Page? = null
        try {
        var pageNumber = 1
        var page = document.startPage(PdfDocument.PageInfo.Builder(PAGE_WIDTH, PAGE_HEIGHT, pageNumber).create())
        openPage = page
        var canvas = page.canvas
        var y = MARGIN.toFloat()

        val subtitlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#445566")
            textSize = 10.5f
            typeface = regularFont
        }
        val bodyPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#142130")
            textSize = 10.5f
            typeface = regularFont
        }

        val contentWidth = PAGE_WIDTH - (MARGIN * 2)

        fun nextPage() {
            checkAccess()
            document.finishPage(page)
            openPage = null
            pageNumber++
            page = document.startPage(PdfDocument.PageInfo.Builder(PAGE_WIDTH, PAGE_HEIGHT, pageNumber).create())
            openPage = page
            canvas = page.canvas
            y = MARGIN.toFloat()
        }

        // Measure the same shaped layouts that will be drawn. No pagination inside a block.
        val headerColor = Color.parseColor("#CCFECC")
        val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK; strokeWidth = 0.7f; style = Paint.Style.STROKE
        }
        val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        val cellPaint = TextPaint(bodyPaint).apply { color = Color.BLACK }
        val headerPaint = TextPaint(cellPaint).apply { typeface = boldFont }
        data class Cell(val x: Float, val top: Float, val width: Float, val height: Float,
                        val layout: StaticLayout, val background: Int? = null)
        data class Line(val top: Float, val layout: StaticLayout)
        class Block {
            val cells = mutableListOf<Cell>()
            val lines = mutableListOf<Line>()
            var height = 0f
        }
        fun cellLayout(text: String, width: Float, paint: TextPaint): StaticLayout =
            StaticLayout.Builder.obtain(text, 0, text.length, paint, (width - 10).toInt().coerceAtLeast(1))
                .setTextDirection(android.text.TextDirectionHeuristics.FIRSTSTRONG_RTL)
                .setAlignment(Layout.Alignment.ALIGN_CENTER).setIncludePad(false).build()
        fun row(block: Block, widths: List<Float>, values: List<String>, heading: Boolean = false) {
            val layouts = values.mapIndexed { i, value -> cellLayout(value, widths[i], if (heading) headerPaint else cellPaint) }
            val height = maxOf(24f, layouts.maxOf { it.height } + 8f)
            var x = 0f
            layouts.forEachIndexed { i, layout ->
                block.cells.add(Cell(x, block.height, widths[i], height, layout, if (heading) headerColor else null))
                x += widths[i]
            }
            block.height += height
        }
        fun addText(block: Block, text: String, indent: Int = 0) {
            val layout = StaticLayout.Builder.obtain(text, 0, text.length, subtitlePaint, contentWidth - indent)
                .setTextDirection(android.text.TextDirectionHeuristics.RTL)
                .setAlignment(Layout.Alignment.ALIGN_NORMAL).setIncludePad(false).build()
            block.lines.add(Line(block.height, layout))
            block.height += layout.height + 5f
        }
        val identityWidths = listOf(44f, 92f, 86f, 212f, 104f, 116f, 116f)
        val statusWidths = listOf(44f, 176f, 78f, 238f, 234f)
        val capacity = (PAGE_HEIGHT - 2 * MARGIN).toFloat()
        val footer = "منشئ التقرير: $creatorName | تاريخ الإنشاء: ${DateUtils.nowDateTimeStr()} | عدد الأفراد: ${reports.size}"
        fun drawBlock(block: Block, employeeNumber: Int) {
            val placement = PdfEmployeePagination.place(block.height, (PAGE_HEIGHT - MARGIN - y).coerceIn(0f, capacity), capacity)
                ?: throw com.altamam.app.model.DomainException("تقرير الفرد رقم $employeeNumber أطول من صفحة واحدة بحجم مقروء؛ اختر فترة تقرير أقصر")
            if (placement.newPage) nextPage()
            checkAccess()
            canvas.save()
            try {
                canvas.translate(MARGIN + (contentWidth - contentWidth * placement.scale) / 2f, y)
                canvas.scale(placement.scale, placement.scale)
                block.cells.forEachIndexed { index, cell ->
                    if (index % 16 == 0) checkAccess()
                    val (logicalX, top, width, height, layout, backgroundColor) = cell
                    val x = ExportPresentation.rtlLeft(contentWidth.toFloat(), logicalX, width)
                    if (backgroundColor != null) {
                        fillPaint.color = backgroundColor
                        canvas.drawRect(x, top, x + width, top + height, fillPaint)
                    }
                    canvas.drawRect(x, top, x + width, top + height, gridPaint)
                    canvas.save()
                    try {
                        canvas.clipRect(x + 4, top + 2, x + width - 4, top + height - 2)
                        canvas.translate(x + 5, top + (height - layout.height) / 2)
                        layout.draw(canvas)
                    } finally { canvas.restore() }
                }
                block.lines.forEach { line ->
                    checkAccess()
                    canvas.save()
                    try {
                        canvas.translate(0f, line.top)
                        line.layout.draw(canvas)
                    } finally { canvas.restore() }
                }
            } finally { canvas.restore() }
            y += placement.height
        }
        reports.forEachIndexed { idx, rep ->
            if (idx % 16 == 0) checkAccess()
            val block = Block()
            val identityValues = listOf((idx + 1).toString(), rep.employee.employeeCode, rep.employee.rank,
                rep.employee.fullName, rep.employee.shiftName, "من " + ReportDateRanges.format(rep.startDate), "إلى " + ReportDateRanges.format(rep.endDate))
            row(block, listOf(44f, 92f, 86f, 212f, 104f, 232f),
                listOf("الرقم", "الرقم (ع)", "الرتبة", "الاسم", "الشفت", "فترة التقرير"), true)
            row(block, identityWidths, identityValues)
            block.height += 12f
            row(block, listOf(44f, 176f, 78f, 472f), listOf("الرقم", "الحالات", "عدد الأيام", "التاريخ (من / إلى)"), true)
            for ((bucketIndex, bucket) in rep.buckets.withIndex()) {
                checkAccess()
                val label = bucket.labelOverride ?: "${bucket.status.name} (${bucket.status.symbol})"
                val style = PdfStatusStyle.from(bucket.status)
                val statusTextPaint = TextPaint(cellPaint).apply { color = style.foreground }
                val spans = ReportDateRanges.group(bucket.individualDates)
                val dates = spans.mapIndexed { i, span ->
                    val prefix = if (spans.size > 1) "${i + 1}- " else ""
                    (prefix + "من " + span.fromText) to (prefix + "إلى " + span.toText)
                }.toMutableList()
                // Existing reporting policy: group-shift leave is count only.
                if (bucket.groupLeaveDaysCount > 0) dates.add("إجازة شفت جماعية" to "${bucket.groupLeaveDaysCount} يوم (عدد فقط)")
                if (dates.isEmpty()) dates.add("—" to "—")
                val fixed = listOf(cellLayout((bucketIndex + 1).toString(), statusWidths[0], cellPaint),
                    cellLayout(label, statusWidths[1], statusTextPaint), cellLayout(bucket.totalDays.toString(), statusWidths[2], cellPaint))
                val dateLayouts = dates.mapIndexed { i, (from, to) ->
                    if (i % 16 == 0) checkAccess()
                    cellLayout(from, statusWidths[3], cellPaint) to cellLayout(to, statusWidths[4], cellPaint)
                }
                val dateHeights = dateLayouts.map { (from, to) -> maxOf(18f, maxOf(from.height, to.height) + 6f) }
                val height = maxOf(24f, fixed.maxOf { it.height } + 8f, dateHeights.sum())
                var x = 0f
                fixed.forEachIndexed { i, layout ->
                    block.cells.add(Cell(x, block.height, statusWidths[i], height, layout, if (i == 1) style.background else null))
                    x += statusWidths[i]
                }
                var top = block.height
                dateLayouts.forEachIndexed { i, (from, to) ->
                    val dateHeight = if (i == dateLayouts.lastIndex) block.height + height - top else dateHeights[i]
                    block.cells.add(Cell(x, top, statusWidths[3], dateHeight, from))
                    block.cells.add(Cell(x + statusWidths[3], top, statusWidths[4], dateHeight, to))
                    top += dateHeight
                }
                block.height += height
            }
            block.height += 8f
            addText(block, "أيام الفترة: ${rep.totalCalendarDays} | الأيام المقيدة: ${rep.recordedDays} | أيام خارج القوة: ${rep.outOfForceDays} | سجلات ناقصة: ${rep.missingEligibleDays}")
            if (rep.historicalIdentityPeriods.isNotEmpty()) {
                addText(block, "البيانات الوظيفية التاريخية حسب سريانها:")
                rep.historicalIdentityPeriods.forEach { h ->
                    checkAccess()
                    addText(block, "${h.fromDate} — ${h.toDate}: ${h.employeeCode} | ${h.rank} | ${h.fullName} | ${h.shiftName}", indent = 8)
                }
            }
            // The final footer travels with the final employee: no footer-only page.
            if (idx == reports.lastIndex) addText(block, footer)
            block.height += 14f
            drawBlock(block, idx + 1)
        }
        if (reports.isEmpty()) {
            val block = Block()
            addText(block, footer)
            drawBlock(block, 0)
        }

        checkAccess()
        document.finishPage(page)
        openPage = null
        // Native PDF serialization can be long. Buffer its small writes and
        // check access around each bounded write to the private staged file.
        // Do not close or flush on failure; the caller owns the destination.
        val guardedOutput = BufferedOutputStream(GuardedFileTransfer.guardedOutput(outputStream, checkAccess), 64 * 1024)
        document.writeTo(guardedOutput)
        guardedOutput.flush()
        checkAccess()
        } finally {
            try { openPage?.let { document.finishPage(it) } } finally { document.close() }
        }
    }
}
