import com.altamam.app.model.AttendanceStatus
import com.altamam.app.model.MonthlyEmployeeRow
import com.altamam.app.util.ExcelHelper
import com.altamam.app.util.DateUtils
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.time.YearMonth
import java.time.Instant
import java.time.LocalDate
import java.util.zip.ZipInputStream
import javax.xml.parsers.DocumentBuilderFactory

fun main(args: Array<String>) {
    val present=AttendanceStatus("p","present","موجود","م","#1565C0")
    val pending=AttendanceStatus("q","pending_confirm","بانتظار التأكيد","؟","#000000")
    val row=MonthlyEmployeeRow("DEMO", "0042", "جندي", "اسم رباعي فرد تجريبي", "A", "الأول", "2028-02-02", null,
        mapOf(2 to present,3 to pending), emptyMap(), setOf(4), setOf(5), setOf(6,29))
    check((1..6).map(row::daySymbol)==listOf("-","م","؟","!","·","…")); println("PASS T22 shared day symbols")
    val bytes=ByteArrayOutputStream(); ExcelHelper.exportMonthlyRosterToXlsx(bytes,YearMonth.of(2028,2),listOf(row),"DEMO", checkAccess = {})
    val workbook=bytes.toByteArray()
    Files.write(Path.of(args[0]),workbook)
    ZipInputStream(ByteArrayInputStream(workbook)).use { zip ->
        var entry=zip.nextEntry
        while(entry!=null && entry.name!="xl/worksheets/sheet1.xml") entry=zip.nextEntry
        check(entry!=null)
        val doc=DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(ByteArrayInputStream(zip.readBytes()))
        val cells=doc.getElementsByTagName("c")
        val values=(0 until cells.length).associate { i -> val e=cells.item(i) as org.w3c.dom.Element; e.getAttribute("r") to e.textContent }
        check(values["B2"]=="0042" && values["D2"]==row.fullName)
        check(listOf("F2","G2","H2","I2","J2","K2").map(values::get)==(1..6).map(row::daySymbol))
        check(values["AH2"]=="…" && values["AH1"]=="29")
        check((doc.getElementsByTagName("sheetView").item(0) as org.w3c.dom.Element).getAttribute("rightToLeft")=="1")
    }
    // A filtered one-person workbook has its first data row at 2, not 3.
    // A two-person workbook places the second employee at 3 and metadata at 4.
    val other = row.copy(employeeId = "DEMO-SECOND", employeeCode = "0099")
    for (fixture in listOf(listOf(row), listOf(other, row))) {
        val output = ByteArrayOutputStream()
        ExcelHelper.exportMonthlyRosterToXlsx(output, YearMonth.of(2028,2), fixture, "DEMO", checkAccess = {})
        ZipInputStream(ByteArrayInputStream(output.toByteArray())).use { zip ->
            var entry = zip.nextEntry
            while (entry != null && entry.name != "xl/worksheets/sheet1.xml") entry = zip.nextEntry
            check(entry != null)
            val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(ByteArrayInputStream(zip.readBytes()))
            val cells = doc.getElementsByTagName("c")
            val values = (0 until cells.length).associate { i ->
                val e = cells.item(i) as org.w3c.dom.Element
                e.getAttribute("r") to e.textContent
            }
            for ((index, employee) in fixture.withIndex()) {
                val r = index + 2
                check(values["B$r"] == employee.employeeCode)
                check(values["G1"] == "2")
                check(values["G$r"] == employee.daySymbol(2))
            }
            val expectedRow = fixture.indexOfFirst { it.employeeId == row.employeeId } + 2
            check(values["B$expectedRow"] == row.employeeCode)
            check(values["G$expectedRow"] == present.symbol)
            check(values["B${fixture.size + 2}"] == null)
            check(values["A${fixture.size + 2}"]?.contains("كشف التمام الشهري") == true)
        }
    }
    println("PASS T20/T22 filtered workbook employee row, day column and metadata separation")
    println("PASS T22/T29 actual XLSX XML, RTL, Arabic and leap month")
    val bad=runCatching { ExcelHelper.readXlsxRows(ByteArrayInputStream(byteArrayOf(1,2,3))) }.exceptionOrNull()
    check(bad is IllegalArgumentException && bad.message!!.contains("Excel")); println("PASS T30 malformed workbook Arabic error")
    val broken=object: java.io.InputStream(){override fun read():Int=throw java.io.IOException("PRIVATE SQL trace")}
    val error=runCatching { ExcelHelper.readXlsxRows(broken) }.exceptionOrNull()
    check(error is IllegalArgumentException && error.message!!.contains("تعذر قراءة") && !error.message!!.contains("PRIVATE")); println("PASS T30 raw I/O error hidden")
    val arabicBroken=object: java.io.InputStream(){override fun read():Int=throw IllegalArgumentException("بيانات خاصة PRIVATE")}
    val arabicError=runCatching { ExcelHelper.readXlsxRows(arabicBroken) }.exceptionOrNull()
    check(arabicError is com.altamam.app.util.ExcelReadException && arabicError.message == "تعذر قراءة ملف Excel؛ تأكد من سلامة الملف وصيغة .xlsx")
    println("PASS T30 untrusted Arabic exception hidden")
    check(DateUtils.nextDailyRolloverInstant(Instant.parse("2028-02-28T21:00:00Z"))==Instant.parse("2028-02-29T21:00:00Z"))
    check(DateUtils.nextDailyRolloverInstant(Instant.parse("2028-02-29T21:01:00Z"))==Instant.parse("2028-03-01T21:00:00Z"))
    check(DateUtils.isWithinStandardCorrectionWindow(LocalDate.of(2028,2,29),LocalDate.of(2028,3,9)))
    check(!DateUtils.isWithinStandardCorrectionWindow(LocalDate.of(2028,2,29),LocalDate.of(2028,3,10)))
    println("PASS T19/T28 leap day, midnight and correction limit")
}
