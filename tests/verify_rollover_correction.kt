/** Pure Kotlin E01-E06 rule regression; no database or device simulated as real. */
import com.altamam.app.util.*

fun main() {
    val ids = RolloverStatusIds("leave", "permission", "pending")
    var count = 0
    fun test(label: String, condition: Boolean) { check(condition) { label }; count++; println("PASS: $label") }
    fun decide(cover: RolloverGrant? = null, ended: RolloverGrant? = null, previous: RolloverPrevious? = null) = DailyRolloverRules.decide(ids,cover,ended,previous)
    test("uninitialized employee remains a gap", decide() == null)
    for (status in listOf("present", "absent", "custom-archived")) {
        test("ordinary carry-forward $status", decide(previous=RolloverPrevious(status,null,null)) == RolloverPlan(status,"auto_rollover"))
    }
    for (type in listOf("leave","permission")) {
        val grant = RolloverGrant("g",type,"reason")
        test("approved $type takes precedence", decide(cover=grant,previous=RolloverPrevious("absent",null,null)) == RolloverPlan(type,"grant_auto","g",reason="reason"))
        val ended = requireNotNull(decide(ended=grant,previous=RolloverPrevious(type,null,null)))
        test("$type expiry yields pending with origin", ended.statusId == "pending" && ended.pendingOriginType == type && ended.sourceType == "smart_pending")
        var current = ended
        repeat(3) { current = requireNotNull(decide(previous=RolloverPrevious(current.statusId,current.pendingOriginType,current.reason))) }
        test("pending $type persists with origin and explanation", current == ended)
        test("unlinked $type is not fabricated into pending", decide(previous=RolloverPrevious(type,null,null)) == null)
        for (source in listOf("correction", "exceptional_correction")) {
            val result = decide(previous=RolloverPrevious(type,null,null,source,null))
            test("standalone $source $type ends in pending", result?.statusId == "pending" && result.pendingOriginType == type && result.grantId == null)
            test("linked $source $type does not fabricate pending", decide(previous=RolloverPrevious(type,null,null,source,"g")) == null)
        }
    }
    val derived = CorrectionRecordedDay("pending","smart_pending",null,"leave","expired")
    test("derived pending may be recalculated", AttendanceCorrectionRules.canRecalculate(derived))
    test("missing eligible record may be considered for recalculation", AttendanceCorrectionRules.canRecalculate(null))
    for (source in listOf("manual","correction","exceptional_correction","grant_auto")) {
        test("protect explicit $source", !AttendanceCorrectionRules.canRecalculate(derived.copy(sourceType=source)))
    }
    test("protect grant link even with automatic source", !AttendanceCorrectionRules.canRecalculate(derived.copy(grantId="g")))
    test("correction detects changed derived state", AttendanceCorrectionRules.differs(derived,RolloverPlan("present","auto_rollover")))
    test("unchanged derived state is not rewritten", !AttendanceCorrectionRules.differs(derived,RolloverPlan("pending","smart_pending",pendingOriginType="leave",reason="expired")))
    println("E rules: $count / $count PASSED")
}
