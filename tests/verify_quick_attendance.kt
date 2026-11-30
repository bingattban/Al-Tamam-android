import com.altamam.app.model.*
import com.altamam.app.util.QuickAttendanceParser as P
fun main() {
    val statuses = listOf("موجود", "غياب", "إجازة", "إذن", "المشفى").mapIndexed { i,n -> AttendanceStatus("s$i", "c$i",n,"$i","#000000") }
    val raw = """*التمـــــام اليـــــــومي لمـوقـع الدوريـــــــات*
*الـيــــــــــوم*: الأحد
*الـتــــــاريخ*: 15/11/2026
*القـــــــــــوه*: ( 62 )
*المــوجـــود*: ( 26 )
*الاجــــــازة*: ( 29 )
*الـغــــيـاب*: ( 3 )
*غياب* 3
1-اياد التميمي
2-عبدالله مرزوق الجابري
3-صادق التميمي
*الإذن*: 3
1-البريك هويدي
2-سعيد البريك القرزي
3-كرامة التميمي
*المشفى*: 1
1-خالد باصريح"""
    val p = P.parse(raw,statuses)
    check(p.date == "2026-11-15")
    check(p.entries.size == 7)
    check(p.entries.map { P.statusKey(it.statusLabel) } == listOf("غياب","غياب","غياب","اذن","اذن","اذن","مشفي"))
    check(p.warnings.isEmpty())
    check(P.matchesName("اياد التميمي","إياد محمد سالم التميمي"))
    check(P.matchesName("عبدالله مرزوق الجابري","عبدالله مرزوق أحمد الجابري"))
    check(!P.matchesName("اياد التميمي","محمد اياد سالم التميمي"))
    check(!P.matchesName("اياد","إياد محمد سالم التميمي"))
    check(!P.matchesName("اياد سالم الجابري","إياد محمد سالم التميمي"))
    check(P.matchingStatuses("الإذن",statuses).single().name == "إذن")
    check(P.matchingStatuses("مستشفى",statuses).isEmpty())
    check(P.parse("التاريخ: ٢٠٢٦/١١/١٥\nغياب 2\n١-أحمد علي",statuses).warnings.size == 1)
    check(runCatching { P.parse("التاريخ: 31/02/2026\nغياب 1\n1-احمد علي",statuses) }.isFailure)
    check(runCatching { P.parse("غياب 1\n1-احمد علي",statuses) }.isFailure)
    check(runCatching { P.parse("التاريخ: 15/11/2026\n1-احمد علي",statuses) }.isFailure)
    check(P.parse("التاريخ: 15/11/2026\nحالة مجهولة: 1\n1-احمد علي",statuses).entries.single().statusLabel == "حالة مجهولة")
    println("16 quick attendance parser checks passed")
}
