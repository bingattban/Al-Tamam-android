import com.altamam.app.ui.state.DailySelectionPolicy
import com.altamam.app.ui.state.TabStateStore
import java.time.YearMonth
fun main() {
    val all = setOf("a", "b", "c")
    val selected = setOf("a", "hidden")
    check(DailySelectionPolicy.toggleVisible(selected, all) == all + "hidden")
    check(DailySelectionPolicy.toggleVisible(all + "hidden", all) == setOf("hidden"))
    check(DailySelectionPolicy.toggleVisible(selected, emptySet()) == selected)
    check(DailySelectionPolicy.keepVisible(selected, all) == setOf("a"))
    check(DailySelectionPolicy.keepVisible(selected, emptySet()).isEmpty())
    check(DailySelectionPolicy.visibleCount(selected, all) == 1)
    check(DailySelectionPolicy.visibleCount(selected, emptySet()) == 0)
    val store = TabStateStore()
    val a = "a" to 1L; val b = "b" to 1L; val revised = "a" to 2L
    val filters = TabStateStore.MonthlyFilterState(YearMonth.of(2026, 11), "shift", "name", 3)
    store.getMonthlyFilters(a); store.saveMonthlyFilters(a, filters)
    check(store.getMonthlyFilters(a) == filters)
    check(store.getMonthlyFilters(b).searchQuery.isEmpty())
    store.saveMonthlyFilters(a, filters)
    check(store.getMonthlyFilters(b).searchQuery.isEmpty())
    store.getMonthlyFilters(a); store.saveMonthlyFilters(a, filters)
    check(store.getMonthlyFilters(revised).page == 0)
    store.saveMonthlyFilters(revised, filters); store.clear(); store.saveMonthlyFilters(revised, filters)
    check(store.getMonthlyFilters(revised).searchQuery.isEmpty())
    println("UI architecture selection/filter policies: 12 checks passed")
}
