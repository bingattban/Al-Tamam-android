import com.altamam.app.util.PdfEmployeePagination

fun main() {
    val p = PdfEmployeePagination
    val capacity = 523f
    var checks = 0
    fun verify(condition: Boolean) { check(condition); checks++ }
    verify(p.place(200f, 523f, capacity) == PdfEmployeePagination.Placement(false, 1f, 200f))
    verify(p.place(200f, 323f, capacity) == PdfEmployeePagination.Placement(false, 1f, 200f))
    verify(p.place(200f, 123f, capacity) == PdfEmployeePagination.Placement(true, 1f, 200f))
    verify(p.place(123f, 123f, capacity) == PdfEmployeePagination.Placement(false, 1f, 123f))
    verify(p.place(124f, 123f, capacity)!!.newPage)
    verify(p.place(523f, 523f, capacity) == PdfEmployeePagination.Placement(false, 1f, 523f))
    verify(p.place(600f, 523f, capacity)!!.let { !it.newPage && it.scale in 0.75f..1f && it.height <= capacity })
    verify(p.place(600f, 100f, capacity)!!.newPage)
    verify(p.place(700f, 523f, capacity) == null)
    verify(p.place(9000f, 523f, capacity) == null)
    verify(runCatching { p.place(Float.NaN, 523f, capacity) }.isFailure)
    verify(runCatching { p.place(100f, -1f, capacity) }.isFailure)
    // 500 heterogeneous employees: greedy sequential packing, no overlapping or split blocks.
    var available = capacity
    var page = 1
    val allocations = mutableListOf<Pair<Int, Float>>()
    repeat(500) { i ->
        val h = (100 + (i * 97) % 590).toFloat()
        val placement = p.place(h, available, capacity) ?: error("Unexpected overflow")
        if (placement.newPage) { verify(placement.height > available); page++; available = capacity }
        verify(placement.height <= available && placement.scale >= p.MIN_SCALE)
        allocations.add(page to placement.height)
        available -= placement.height
    }
    verify(allocations.size == 500)
    verify(allocations.groupBy { it.first }.values.all { rows -> rows.sumOf { it.second.toDouble() } <= capacity + 0.001 })
    println("PASS PDF employee pagination: $checks checks, 500 employees")
}
