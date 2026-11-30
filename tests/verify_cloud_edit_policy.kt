import com.altamam.app.model.UserRole
import com.altamam.app.security.CloudEditPolicy
import java.util.UUID

fun main() {
    val p = CloudEditPolicy
    for (connected in listOf(false,true)) for (confirmed in listOf(false,true)) {
        check(p.access(true,connected,confirmed)==CloudEditPolicy.Access.LOCAL_TEST)
        check((p.access(false,connected,confirmed)==CloudEditPolicy.Access.HOSTED_ALLOWED)==(connected && confirmed))
    }
    for (actor in UserRole.entries) for (previous in UserRole.entries) {
        val expected = actor==UserRole.SUPER_ADMIN || (actor==UserRole.ADMIN && previous==UserRole.SUPERVISOR)
        check(p.canOverride(actor,previous)==expected)
        for (allowed in listOf(false,true)) {
            val conflict = CloudEditPolicy.Conflict(UUID.randomUUID(),2,previous,"التمام اليومي",allowed)
            check(conflict.mayConfirm(actor)==(expected && allowed))
            check(conflict.message(actor).contains(p.label(previous)))
            check(conflict.message(actor).contains("التمام اليومي"))
            check(conflict.message(actor).contains("هل تريد") == (expected && allowed))
        }
    }
    for (actor in UserRole.entries) {
        check(!p.canOverride(actor,null))
        val unknown = CloudEditPolicy.Conflict(UUID.randomUUID(),4,null,"التمام اليومي",true)
        check(!unknown.mayConfirm(actor))
        check(!unknown.message(actor).contains("هل تريد"))
    }
    println("PASS: connection gate, all 9 role combinations, server veto, Arabic conflict messages and unknown-role denial")
}
