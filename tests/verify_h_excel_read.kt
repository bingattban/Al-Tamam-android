import com.altamam.app.util.ExcelHelper
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

fun main() {
    val headers = listOf("الرقم", "الرقم (ع)", "الرتبة", "الاسم", "الشفت")
    fun row(n: Int, values: List<String>) = "<row r=\"$n\">" + values.mapIndexed { i,v ->
        "<c r=\"${'A'+i}$n\" t=\"inlineStr\"><is><t>$v</t></is></c>"
    }.joinToString("") + "</row>"
    fun sheet(body: String) = "<worksheet xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\"><sheetData>$body</sheetData></worksheet>"
    fun book(body: String, other: String? = null): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            fun entry(name: String, value: String) { zip.putNextEntry(ZipEntry(name)); zip.write(value.toByteArray()); zip.closeEntry() }
            entry("[Content_Types].xml", "<Types/>")
            entry("xl/workbook.xml", """<workbook xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships"><sheets><sheet name="first" r:id="rId2"/></sheets></workbook>""")
            entry("xl/_rels/workbook.xml.rels", """<Relationships><Relationship Id="rId2" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet" Target="worksheets/sheet2.xml"/></Relationships>""")
            if (other != null) entry("xl/worksheets/sheet1.xml", sheet(other))
            entry("xl/worksheets/sheet2.xml", sheet(body))
        }
        return out.toByteArray()
    }
    fun read(bytes: ByteArray) = ExcelHelper.readXlsxRows(ByteArrayInputStream(bytes))
    fun reject(label: String, bytes: ByteArray) { check(runCatching { read(bytes) }.isFailure) { label }; println("PASS $label") }
    val h = row(1, headers)
    val data = row(2, listOf("1","0042.0","جندي","اسم رباعي فرد تجريبي","الأول"))
    check(read(book(h+data, row(1,listOf("wrong")))).single().second[1] == "0042.0")
    println("PASS first logical worksheet and exact text identifier")
    val ordinals = read(book(h + row(2, listOf("", "0007", "جندي", "اسم رباعي فرد تجريبي", "الأول")) +
        row(3, listOf("8", "0008", "جندي", "اسم رباعي فرد آخر", "الأول")) +
        row(4, listOf("8", "0009", "جندي", "اسم رباعي فرد ثالث", "الأول"))))
    check(ordinals.map { it.second[0] } == listOf("", "8", "8"))
    check(ordinals.map { it.second[1] } == listOf("0007", "0008", "0009"))
    println("PASS J08 empty and repeated ordinal, exact text identifiers")
    val formula = "<row r=\"2\"><c r=\"B2\"><f>1+1</f><v>2</v></c></row>"
    reject("formula in required columns", book(h+formula))
    val numeric = "<row r=\"2\"><c r=\"B2\"><v>1.234E3</v></c></row>"
    check(read(book(h+numeric)).single().second[1] == "1234")
    println("PASS precise numeric identifier")
    reject("overprecision numeric identifier", book(h+numeric.replace("1.234E3", "1234567890123456")))
    reject("duplicate physical row", book(h+data+data))
    reject("empty workbook", book(h))
    reject("invalid header", book(row(1, listOf("bad"))+data))
    reject("malformed zip", byteArrayOf(1,2,3))
    reject("invalid column reference", book(h+"<row r=\"3\"><c r=\"ZZZZZZZZZZ3\"><v>1</v></c></row>"))
    val many = (2..1001).joinToString("") { n -> row(n,listOf(n.toString(),"D$n","جندي","اسم رباعي فرد تجريبي","الأول")) }
    check(read(book(h+many)).size == 1000)
    println("PASS 1000 Arabic rows")
    val valid = book(h+data)
    var checks = 0
    check(ExcelHelper.readXlsxRows(ByteArrayInputStream(valid)) { checks++ } == read(valid))
    check(checks > 10)
    for (stop in 1..checks) {
        var visited = 0
        val failure = runCatching {
            ExcelHelper.readXlsxRows(ByteArrayInputStream(valid)) {
                if (++visited == stop) error("private callback details")
            }
        }.exceptionOrNull()
        check(failure is com.altamam.app.util.ExcelReadException && visited == stop)
        check(failure.message?.contains("صلاحية الوصول") == true && failure.message?.contains("private") == false)
    }
    println("PASS revocation at every one of $checks reader checkpoints, no partial result or private error")
    // ZIP order is arbitrary: worksheet data may precede the workbook metadata.
    val reordered = ByteArrayOutputStream()
    ZipOutputStream(reordered).use { zip ->
        fun entry(name: String, content: String) {
            zip.putNextEntry(ZipEntry(name)); zip.write(content.toByteArray()); zip.closeEntry()
        }
        entry("xl/worksheets/unused.xml", "unused-private-data".repeat(80_000))
        entry("xl/worksheets/sheet2.xml", sheet(h + "<row r=\"2\"><c r=\"B2\" t=\"s\"><v>0</v></c></row>"))
        entry("xl/sharedStrings.xml", "<sst><si><t>000042</t></si></sst>")
        entry("xl/workbook.xml", """<workbook xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships"><sheets><sheet r:id="rId2"/></sheets></workbook>""")
        entry("xl/_rels/workbook.xml.rels", """<Relationships><Relationship Id="rId2" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet" Target="worksheets/sheet2.xml"/></Relationships>""")
    }
    check(read(reordered.toByteArray()).single().second[1] == "000042")
    println("PASS reordered parts, unused worksheet and shared string identifier")

    var closed = false
    var postCloseChecks = 0
    val input = object : ByteArrayInputStream(book(h+many)) {
        override fun close() { closed = true; super.close() }
    }
    val denied = runCatching {
        ExcelHelper.readXlsxRows(input) {
            if (closed && ++postCloseChecks == 20) error("revoked during XML")
        }
    }.exceptionOrNull()
    check(denied is com.altamam.app.util.ExcelReadException && closed && postCloseChecks == 20)
    println("PASS revocation during buffered XML processing after ZIP input closure")
}
