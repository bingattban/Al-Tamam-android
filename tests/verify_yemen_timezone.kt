/**
 * Deterministic section B12 Yemen-time tests, runnable without Android SDK.
 * From project root:
 *   kotlinc app/src/main/java/com/altamam/app/model/Models.kt \
 *     app/src/main/java/com/altamam/app/util/DateUtils.kt \
 *     tests/verify_yemen_timezone.kt -include-runtime -d /tmp/altamam-yemen-timezone-tests.jar
 *   java -jar /tmp/altamam-yemen-timezone-tests.jar
 */
import com.altamam.app.util.DateUtils
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.TimeZone

private var testCount = 0

private fun verify(name: String, checkBody: () -> Unit) {
    checkBody()
    testCount++
    println("PASS: $name")
}

fun main() {
    val zone = ZoneId.of("Asia/Aden")
    verify("approved official zone") {
        check(DateUtils.OFFICIAL_ZONE_ID == zone)
        check(DateUtils.OFFICIAL_ZONE_ID.rules.getOffset(Instant.parse("2026-11-23T21:00:00Z")).totalSeconds == 3 * 3600)
    }

    val checks = listOf(
        // UTC instants, next official midnight in Yemen (UTC+3).
        "2026-11-23T20:59:59Z" to "2026-11-23T21:00:00Z",
        "2026-11-23T21:00:00Z" to "2026-11-24T21:00:00Z",
        "2026-11-23T21:00:10Z" to "2026-11-24T21:00:00Z",
        "2026-11-23T21:00:59Z" to "2026-11-24T21:00:00Z",
        "2026-11-23T21:01:00Z" to "2026-11-24T21:00:00Z",
        "2026-02-28T20:59:59Z" to "2026-02-28T21:00:00Z",
        "2026-12-31T21:00:00Z" to "2027-01-01T21:00:00Z"
    )
    for ((reference, expected) in checks) {
        verify("rollover $reference") {
            check(DateUtils.nextDailyRolloverInstant(Instant.parse(reference)) == Instant.parse(expected))
        }
    }

    val originalZone = TimeZone.getDefault()
    try {
        for (deviceZone in listOf("UTC", "America/Los_Angeles", "Pacific/Honolulu", "Asia/Tokyo")) {
            TimeZone.setDefault(TimeZone.getTimeZone(deviceZone))
            verify("independent from phone timezone $deviceZone") {
                check(DateUtils.OFFICIAL_ZONE_ID == zone)
                for ((reference, expected) in checks) {
                    check(DateUtils.nextDailyRolloverInstant(Instant.parse(reference)) == Instant.parse(expected))
                }
                val before = Instant.now()
                val localToday = DateUtils.today()
                val savedStamp = DateUtils.nowDateTimeStr()
                val after = Instant.now()
                // Allow crossing the official midnight boundary during test execution.
                check(localToday == before.atZone(zone).toLocalDate() || localToday == after.atZone(zone).toLocalDate())
                val stampAsYemenInstant = LocalDateTime.parse(savedStamp, DateUtils.ISO_DATETIME).atZone(zone).toInstant()
                check(!stampAsYemenInstant.isBefore(before.minusSeconds(2)))
                check(!stampAsYemenInstant.isAfter(after.plusSeconds(2)))
            }
        }
    } finally {
        TimeZone.setDefault(originalZone)
    }

    verify("attendance dates remain calendar dates") {
        check(DateUtils.formatDate(LocalDate.of(2026, 11, 24)) == "2026-11-24")
        check(DateUtils.datesBetweenInclusive(LocalDate.of(2026, 11, 23), LocalDate.of(2026, 11, 24)).size == 2)
    }
    println("All $testCount Yemen time zone checks passed.")
}
