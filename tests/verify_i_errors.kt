import com.altamam.app.model.DomainException
import com.altamam.app.model.UserFacingErrors

fun main() {
    val fallback = "تعذر إتمام العملية؛ يرجى إعادة المحاولة"
    val examples = listOf(
        DomainException("تم إلغاء الجلسة") to "تم إلغاء الجلسة",
        DomainException("") to fallback,
        IllegalStateException("SQLite constraint failed: users.password_hash; DEMO_PRIVATE") to fallback,
        java.io.IOException("/data/user/0/com.altamam.app/private.db") to fallback,
        javax.crypto.AEADBadTagException("Tag mismatch") to fallback,
        IllegalArgumentException("invalid input") to fallback
    )
    for ((error, expected) in examples) check(UserFacingErrors.message(error, fallback) == expected)
    println("PASS: ${examples.size} production error-policy checks (T30)")
}
