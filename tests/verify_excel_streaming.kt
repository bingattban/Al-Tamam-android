import com.altamam.app.model.AttendanceStatus
import com.altamam.app.model.MonthlyEmployeeRow
import com.altamam.app.util.ExcelHelper
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.time.YearMonth
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import javax.xml.parsers.DocumentBuilderFactory

fun main() {
    val custom = AttendanceStatus("custom", "custom", "مأمورية", "ب", "#AABBCC", "#102030")
    val rows = (1..500).map { i -> MonthlyEmployeeRow(
        employeeId="e$i", employeeCode=i.toString().padStart(5,'0'), rank="جندي", fullName="اسم & < تجريبي $i", shiftId="s", shiftName="الأول", joinedDate="2026-11-01", removedDate=null,
        dayStatuses=(1..30).associateWith { custom }, dayRecords=emptyMap()) }
    val output=ByteArrayOutputStream()
    ExcelHelper.exportMonthlyRosterToXlsx(output,YearMonth.of(2026,11),rows,"الكل", checkAccess = {})
    val parts=mutableMapOf<String,ByteArray>()
    ZipInputStream(ByteArrayInputStream(output.toByteArray())).use { zip ->
        while (true) { val entry=zip.nextEntry ?: break; parts[entry.name]=zip.readBytes();zip.closeEntry() }
    }
    val sheet=parts.getValue("xl/worksheets/sheet1.xml")
    val xml=DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(ByteArrayInputStream(sheet))
    check(xml.getElementsByTagName("row").length==502)
    check(xml.getElementsByTagName("c").length==1+35*501)
    check(sheet.toString(Charsets.UTF_8).contains("اسم &amp; &lt; تجريبي 500"))
    check(sheet.toString(Charsets.UTF_8).contains("00001"))
    check(sheet.toString(Charsets.UTF_8).contains("rightToLeft=\"1\""))
    check(parts.getValue("xl/styles.xml").toString(Charsets.UTF_8).contains("FFAABBCC"))
    System.getProperty("test.xlsx.output")?.let { File(it).writeBytes(output.toByteArray()) }
    println("PASS 500 rows, all cells, XML escaping, text identifiers, RTL and historical colors; worksheet ${sheet.size} bytes")
    // Revocation during either palette scan or worksheet generation must propagate
    // out of the exporter, including a revocation after ZIP finalization.
    var checkpoints = 0
    val verified = ByteArrayOutputStream()
    ExcelHelper.exportMonthlyRosterToXlsx(verified, YearMonth.of(2026,11), rows, "الكل") { checkpoints++ }
    val expectedPerPass = (rows.size + 15) / 16
    check(checkpoints == expectedPerPass * 2 + 4)
    val verifiedParts = mutableMapOf<String, ByteArray>()
    ZipInputStream(ByteArrayInputStream(verified.toByteArray())).use { zip ->
        while (true) { val entry = zip.nextEntry ?: break; verifiedParts[entry.name] = zip.readBytes(); zip.closeEntry() }
    }
    check(parts.keys == verifiedParts.keys && parts.all { (name, bytes) -> bytes.contentEquals(verifiedParts.getValue(name)) })
    println("PASS guarded and unguarded exports have identical XML parts; $checkpoints checkpoints")
    for (stopAt in listOf(1, 5, expectedPerPass + 3, expectedPerPass + 10, checkpoints - 1, checkpoints)) {
        var visited = 0
        val denied = IllegalStateException("session revoked at checkpoint $stopAt")
        val aborted = ByteArrayOutputStream()
        val failure = runCatching {
            ExcelHelper.exportMonthlyRosterToXlsx(aborted, YearMonth.of(2026,11), rows, "الكل") {
                if (++visited == stopAt) throw denied
            }
        }.exceptionOrNull()
        check(failure === denied && visited == stopAt)
        if (stopAt <= expectedPerPass + 2) check(aborted.size() == 0)
    }
    println("PASS six revocation points abort generation without reporting success")
    fun ignoredArchive(sizes: List<Int>, relevant: Boolean = false): ByteArray {
        val out=ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            sizes.forEachIndexed { index,size ->
                zip.putNextEntry(ZipEntry(if (relevant) "xl/worksheets/sheet$index.xml" else "ignored-$index")); val block=ByteArray(8192)
                var left=size;while(left>0){val n=minOf(left,block.size);zip.write(block,0,n);left-=n};zip.closeEntry()
            }
        };return out.toByteArray()
    }
    val max=32*1024*1024
    fun error(sizes:List<Int>)=runCatching { ExcelHelper.readXlsxRows(ByteArrayInputStream(ignoredArchive(sizes))) }.exceptionOrNull()?.message.orEmpty()
    check(error(listOf(max+1)).contains("الحد الآمن"))
    check(error(listOf(max,max,1)).contains("الحد الآمن"))
    check(error(listOf(max,max)).contains("ملف Excel غير صالح"))
    println("PASS ignored ZIP part limit, total limit and exact boundary")
    // Retained worksheets must consume the exact same decompression budget.
    fun retainedError(sizes: List<Int>) = runCatching {
        ExcelHelper.readXlsxRows(ByteArrayInputStream(ignoredArchive(sizes, relevant = true)))
    }.exceptionOrNull()?.message.orEmpty()
    check(retainedError(listOf(max + 1)).contains("الحد الآمن"))
    check(retainedError(listOf(max, max, 1)).contains("الحد الآمن"))
    check(retainedError(listOf(max, max)).contains("ملف Excel غير صالح"))
    println("PASS retained ZIP part limit, total limit and exact boundary")

}
