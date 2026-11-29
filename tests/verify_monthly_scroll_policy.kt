import com.altamam.app.ui.state.MonthlyScrollPolicy

fun main() {
    var count = 0
    for (scale in 1..4) {
        val prefix = 188 * scale
        val shift = 90 * scale
        val dayWidth = 34 * scale
        val name = 140 * scale
        for (day in 1..31) {
            val target = MonthlyScrollPolicy.todayOffset(day, prefix, shift, dayWidth)
            check(prefix + name + shift + (day - 1) * dayWidth - target == name)
            for (days in day..31) {
                val viewport = 320 * scale
                val maxScroll = (prefix + name + shift + days * dayWidth - viewport).coerceAtLeast(0)
                val actual = target.coerceAtMost(maxScroll)
                val start = prefix + name + shift + (day - 1) * dayWidth - actual
                check(start >= name && start + dayWidth <= viewport)
                count++
            }
        }
        for (day in listOf(-1, 0, 32)) { check(MonthlyScrollPolicy.todayOffset(day, prefix, shift, dayWidth) == 0); count++ }
    }
    println("$count monthly scroll geometry checks passed")
}
