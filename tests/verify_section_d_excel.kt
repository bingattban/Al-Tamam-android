import com.altamam.app.model.AttendanceStatus
import com.altamam.app.model.MonthlyEmployeeRow
import com.altamam.app.util.ExcelHelper
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.time.YearMonth
import java.io.ByteArrayInputStream
import java.util.zip.ZipInputStream
import javax.xml.parsers.DocumentBuilderFactory
import org.w3c.dom.Element

fun main(args: Array<String>) {
    require(args.size == 1) { "Usage: verify_section_d_excel <output.xlsx>" }
    val present = AttendanceStatus("present", "present", "موجود", "م", "#1565C0")
    val custom = AttendanceStatus("custom-7", "custom-7", "مأمورية", "ب", "#AABBCC", "#102030")
    val pending = AttendanceStatus("pending", "pending_confirm", "بانتظار التأكيد", "؟", "#000000")
    val row = MonthlyEmployeeRow(
        employeeId = "p-1", employeeCode = "0042", rank = "ملازم", fullName = "أحمد محمد علي باوزير",
        shiftId = "shift-1", shiftName = "الشفت الأول", joinedDate = "2026-11-01", removedDate = null,
        dayStatuses = mapOf(1 to present, 2 to custom, 3 to pending, 7 to present.copy(colorHex = "#123456")),
        dayRecords = emptyMap(), missingEligibleDays = setOf(4), outsideSelectedShiftDays = setOf(5, 6)
    )
    val output = ByteArrayOutputStream()
    ExcelHelper.exportMonthlyRosterToXlsx(output, YearMonth.of(2026, 11), listOf(row), "الصباحي (حسب الشفت الفعلي لكل يوم)", checkAccess = {})
    require(output.size() > 1000)
    Files.write(Path.of(args[0]), output.toByteArray())
    val documents = mutableMapOf<String, org.w3c.dom.Document>()
    ZipInputStream(ByteArrayInputStream(output.toByteArray())).use { zip ->
        while (true) {
            val entry = zip.nextEntry ?: break
            if (entry.name.endsWith("sheet1.xml") || entry.name.endsWith("styles.xml")) {
                documents[entry.name] = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(ByteArrayInputStream(zip.readBytes()))
            }
            zip.closeEntry()
        }
    }
    val sheet = documents.getValue("xl/worksheets/sheet1.xml")
    val styles = documents.getValue("xl/styles.xml")
    val nodes = sheet.getElementsByTagName("c")
    val cells = (0 until nodes.length).associate { i -> (nodes.item(i) as Element).let { it.getAttribute("r") to it } }
    fun element(tag: String, i: Int = 0) = styles.getElementsByTagName(tag).item(i) as Element
    fun style(ref: String): Element = (element("cellXfs").getElementsByTagName("xf").item(cells.getValue(ref).getAttribute("s").toInt()) as Element)
    fun color(ref: String): String = (element("fills").getElementsByTagName("fill").item(style(ref).getAttribute("fillId").toInt()) as Element)
        .getElementsByTagName("fgColor").let { if (it.length == 0) "" else (it.item(0) as Element).getAttribute("rgb") }
    check(listOf("A1", "B1", "C1", "D1", "E1", "F1", "AI1").map { cells.getValue(it).textContent } == listOf("الرقم", "الرقم (ع)", "الرتبة", "الاسم", "الشفت", "1", "30"))
    check(cells.getValue("B2").textContent == "0042" && cells.getValue("B2").getAttribute("t") == "inlineStr")
    check(color("A1") == "FFCCFECC" && color("A2") == "FFCCFECC")
    check(color("F2") == "FF1565C0" && color("G2") == "FFAABBCC" && color("H2") == "FF000000" && color("L2") == "FF123456")
    check(color("I2") == "" && color("J2") == "" && color("M2") == "")
    check(listOf("A1", "D2", "F2", "I2").all { style(it).getAttribute("borderId") == "1" })
    check((sheet.getElementsByTagName("pane").item(0) as Element).getAttribute("topLeftCell") == "F2")
    check((sheet.getElementsByTagName("mergeCell").item(0) as Element).getAttribute("ref") == "A3:AI3")
    val view = sheet.getElementsByTagName("sheetView").item(0) as Element
    check(view.getAttribute("rightToLeft") == "1" && view.getAttribute("showGridLines") == "1")
    val borders = element("borders").getElementsByTagName("border")
    for ((ref, cell) in cells) {
        if (ref == "A3") continue // merged metadata, not part of the roster grid
        check(cell.getAttribute("s").toInt() > 0)
        val xf = style(ref)
        check(xf.getAttribute("applyBorder") == "1")
        val border = borders.item(xf.getAttribute("borderId").toInt()) as Element
        for (side in listOf("left", "right", "top", "bottom")) {
            val edge = border.getElementsByTagName(side).item(0) as Element
            check(edge.getAttribute("style") == "thin")
            check((edge.getElementsByTagName("color").item(0) as Element).getAttribute("rgb") == "FF000000")
        }
        check((xf.getElementsByTagName("alignment").item(0) as Element).getAttribute("readingOrder") == "2")
    }
    println("PASS explicit black four-sided borders and RTL reading order for all 70 roster cells")
    println("Excel export created: ${output.size()} bytes; 8 reference-layout and color checks passed")
}
