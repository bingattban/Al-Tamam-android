import com.altamam.app.util.DateUtils
import java.time.Instant
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter
import java.util.TimeZone

fun main() {
    val fmt = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ssXXX")
    val original = TimeZone.getDefault()
    try {
        for (zone in listOf("UTC", "America/Los_Angeles", "Asia/Tokyo", "Pacific/Honolulu")) {
            TimeZone.setDefault(TimeZone.getTimeZone(zone))
            val before = Instant.now()
            val stamp = OffsetDateTime.parse(DateUtils.nowEventTimestamp(), fmt)
            check(stamp.offset.totalSeconds == 10800)
            check(!stamp.toInstant().isBefore(before.minusSeconds(1)))
            check(!stamp.toInstant().isAfter(Instant.now()))
            check(DateUtils.isValidIsoDate("2028-02-29"))
            check(!DateUtils.isValidIsoDate("2026-02-29"))
            check(!DateUtils.isValidIsoDate(" 2026-01-01"))
            check(!DateUtils.isValidIsoDate("2026-1-01"))
            println("PASS offset-aware events + canonical dates in $zone")
        }
    } finally { TimeZone.setDefault(original) }
}
