import com.altamam.app.model.AttendanceStatus
import com.altamam.app.util.PdfStatusStyle

fun main() {
    val base = AttendanceStatus("test", "custom_test", "حالة تجريبية", "خ", "#6A1B9A")
    var passed = 0
    fun verify(condition: Boolean, label: String) {
        check(condition) { label }
        passed++
    }
    val palette = listOf("#1565C0", "#C62828", "#E69900", "#2E7D32", "#000000", "#6A1B9A", "#FFFFFF", "#abcdef")
    for (hex in palette) {
        val style = PdfStatusStyle.from(base.copy(colorHex = hex))
        verify(style.background == (0xFF000000L or hex.drop(1).toLong(16)).toInt(), "preserve status color: $hex")
        verify(PdfStatusStyle.contrast(style.background, style.foreground) >= 4.5, "legibility: $hex")
    }
    val amber = PdfStatusStyle.from(base.copy(colorHex = "#E69900"))
    verify(amber.foreground == 0xFF000000.toInt(), "amber requires black text")
    val dark = PdfStatusStyle.from(base.copy(colorHex = "#000000", textColorHex = "#000000"))
    verify(dark.foreground == 0xFFFFFFFF.toInt(), "dark requires white text")
    val preferred = PdfStatusStyle.from(base.copy(colorHex = "#FFFFFF", textColorHex = "#123456"))
    verify(preferred.foreground == 0xFF123456.toInt(), "retain legible configured text")
    val badForeground = PdfStatusStyle.from(base.copy(textColorHex = "invalid"))
    verify(badForeground.background == 0xFF6A1B9A.toInt() && badForeground.foreground == 0xFFFFFFFF.toInt(), "invalid text does not affect status background")
    for (invalid in listOf("", "#123", "#00123456", "red", "#ZZZZZZ")) {
        val style = PdfStatusStyle.from(base.copy(colorHex = invalid))
        verify(style.background == 0xFFE5E7EB.toInt() && style.foreground == 0xFF111827.toInt(), "neutral fallback: $invalid")
    }
    val historical = base.copy(colorHex = "#123456", isArchived = true)
    verify(PdfStatusStyle.from(historical).background == 0xFF123456.toInt(), "historical archived status is not excluded")
    verify(PdfStatusStyle.from(historical) != PdfStatusStyle.from(base), "historical color distinct from current color")
    println("PDF status style: $passed checks passed")
}
