import com.altamam.app.util.ExcelHelper
import com.altamam.app.model.MonthlyEmployeeRow
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.time.YearMonth
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import java.util.zip.ZipInputStream
import javax.xml.parsers.DocumentBuilderFactory

fun main() {
    var checks = 0
    val headers = listOf("الرقم", "الرقم (ع)", "الرتبة", "الاسم", "الشفت")
    fun cell(ref: String, value: String) = "<c r=\"$ref\" t=\"inlineStr\"><is><t>$value</t></is></c>"
    fun row(n: Int, cells: String) = "<row r=\"$n\">$cells</row>"
    val header = row(1, headers.mapIndexed { i,v -> cell("${'A'+i}1",v) }.joinToString(""))
    fun book(body: String, shared: String? = null, prefixPart: String? = null, prefix: String = ""): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            fun entry(name: String, content: String) { zip.putNextEntry(ZipEntry(name)); zip.write(((if (name == prefixPart) prefix else "") + content).toByteArray()); zip.closeEntry() }
            entry("xl/workbook.xml", """<workbook xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships"><sheets><sheet r:id="rId1"/></sheets></workbook>""")
            entry("xl/_rels/workbook.xml.rels", """<Relationships><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet" Target="worksheets/sheet1.xml"/></Relationships>""")
            entry("xl/worksheets/sheet1.xml", "<worksheet><sheetData>$header$body</sheetData></worksheet>")
            if (shared != null) entry("xl/sharedStrings.xml", "<sst>$shared</sst>")
        }
        return out.toByteArray()
    }
    fun read(bytes: ByteArray) = ExcelHelper.readXlsxRows(ByteArrayInputStream(bytes))
    fun reject(bytes: ByteArray, message: String) { check(runCatching { read(bytes) }.exceptionOrNull()?.message.orEmpty().contains(message)); checks++ }
    val dataRow = row(2, cell("B2", "0007"))
    for ((part, root) in listOf("xl/workbook.xml" to "workbook", "xl/_rels/workbook.xml.rels" to "Relationships",
        "xl/worksheets/sheet1.xml" to "worksheet", "xl/sharedStrings.xml" to "sst")) {
        val shared = if (root == "sst") "<si><t>0007</t></si>" else null
        for (declaration in listOf("<!DOCTYPE $root>", "<!DOCTYPE $root [<!ENTITY demo 'synthetic'>]>", "<!DOCTYPE $root SYSTEM 'urn:altamam:test'>")) {
            reject(book(dataRow, shared, part, declaration), "DTD")
        }
        check(read(book(dataRow, shared, part, "<?xml version=\"1.0\"?><!-- <!DOCTYPE example> -->")).single().second[1] == "0007"); checks++
    }
    check(read(book(row(2, cell("B2", "A&amp;B")))).single().second[1] == "A&B"); checks++
    val max = "x".repeat(32767)
    check(read(book(row(2, cell("B2", max)))).single().second[1] == max); checks++
    reject(book(row(2, cell("B2", max+"x"))), "نص خلية")
    val rich = "<c r=\"B2\" t=\"inlineStr\"><is><r><t>00</t></r><r><t>07</t></r></is></c>"
    check(read(book(row(2,rich))).single().second[1] == "0007"); checks++
    reject(book(row(2,rich.replace("00",max))), "نص خلية")
    reject(book(row(2,"<c r=\"B2\"><v>1</v><v>2</v></c>")), "قيم متعددة")
    fun sharedRef(n:Int) = row(n,"<c r=\"B$n\" t=\"s\"><v>0</v></c>")
    check(read(book(sharedRef(2),"<si><t>0007</t></si>")).single().second[1] == "0007"); checks++
    reject(book(sharedRef(2),"<si><t>${max}x</t></si>"), "نص خلية")
    reject(book((2..258).joinToString("") { sharedRef(it) },"<si><t>$max</t></si>"), "نصوص صفوف")
    reject(book(sharedRef(2),"<si><t>$max</t></si>".repeat(257)), "جدول النصوص")
    reject(book(sharedRef(2),"<si/>".repeat(250001)), "جدول النصوص")
    check(read(book(row(2,cell("B2","0007")+"<c r=\"F2\" t=\"s\"><v>999</v></c>"))).single().second[1] == "0007"); checks++
    // Phonetic hints are display annotations, not identifier/name characters.
    val phonetic = """<rPh sb="0" eb="2"><t>99</t></rPh>"""
    check(read(book(sharedRef(2), "<si><r><t>00</t></r><r><t>07</t></r>$phonetic</si>")).single().second[1] == "0007"); checks++
    check(read(book(row(2, """<c r="B2" t="inlineStr"><is><r><t>00</t></r><r><t>07</t></r>$phonetic</is></c>"""))).single().second[1] == "0007"); checks++
    check(read(book(row(2, """<c r="B2" t="inlineStr"><is><t>0007</t>$phonetic</is></c>"""))).single().second[1] == "0007"); checks++
    reject(book("<row r=\"2\"><row r=\"3\">${cell("B3", "0007")}</row></row>"), "تداخل صفوف")
    reject(book(row(2, """<c r="B2"><c r="C2"><v>1</v></c></c>""")), "تداخل خلايا")
    reject(book(cell("B2", "0007")), "تداخل خلايا")
    reject(book(sharedRef(2), "<si><si><t>0007</t></si></si>"), "تداخل غير صالح")
    // Cancellation is checked even while skipping a large annotation subtree.
    val withHints = book(sharedRef(2), "<si><t>0007</t><rPh sb=\"0\" eb=\"2\">${"<t>9</t>".repeat(300)}</rPh></si>")
    var checkpoints = 0
    check(ExcelHelper.readXlsxRows(ByteArrayInputStream(withHints)) { checkpoints++ }.single().second[1] == "0007"); checks++
    for (stop in 1..checkpoints) {
        var visited = 0
        check(runCatching { ExcelHelper.readXlsxRows(ByteArrayInputStream(withHints)) { if (++visited == stop) error("revoked") } }.exceptionOrNull()?.message?.contains("صلاحية الوصول") == true)
    }
    checks++
    val many = (2..20001).joinToString("") { n -> row(n, cell("B$n","$n")+cell("C$n","جندي")+cell("D$n","اسم رباعي فرد تجريبي")+cell("E$n","الأول")) }
    check(read(book(many)).size == 20000); checks++
    reject(book(many + row(20002,cell("B20002","last"))), "20000")
    fun export(name:String): ByteArray {
        val out = ByteArrayOutputStream()
        val employee=MonthlyEmployeeRow(employeeId="e", employeeCode="00007", rank="جندي", fullName=name, shiftId="s", shiftName="الأول", joinedDate="2026-11-01", removedDate=null, dayStatuses=emptyMap(), dayRecords=emptyMap())
        ExcelHelper.exportMonthlyRosterToXlsx(out,YearMonth.of(2026,11),listOf(employee),"الكل", checkAccess = {})
        return out.toByteArray()
    }
    for (name in listOf("\u0000", "\uD800", "\uFFFE")) { check(runCatching { export(name) }.isFailure); checks++ }
    for (name in listOf("  اسم & تجريبي 😀  ", "أحمد محمد", "&<>\"'\r\n\t😀", "x".repeat(32767), "&".repeat(32767))) {
        ZipInputStream(ByteArrayInputStream(export(name))).use { zip ->
            while(true) { val entry=zip.nextEntry ?: break; if(entry.name.endsWith("sheet1.xml")) {
                val doc=DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(ByteArrayInputStream(zip.readBytes()))
                val nodes=doc.getElementsByTagName("t"); check((0 until nodes.length).any { nodes.item(it).textContent==name }); checks++
            }; zip.closeEntry() }
        }
    }
    check(runCatching { export("x".repeat(32768)) }.isFailure); checks++
    // Read the actual exported data columns back. The trailing metadata row is
    // intentionally still visible to the import preview as a non-employee row.
    val roundTrip = read(export("اسم & تجريبي 😀"))
    check(roundTrip.first().second == listOf("1", "00007", "جندي", "اسم & تجريبي 😀", "الأول")); checks++
    check(roundTrip.size == 2 && roundTrip.last().second.drop(1).all { it.isEmpty() }); checks++

    println("Phase 06F Excel: $checks checks passed")
}
