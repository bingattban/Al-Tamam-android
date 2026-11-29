package com.altamam.app.util

import com.altamam.app.model.*
import java.time.LocalDate

/** Conservative, offline parsing: totals never generate attendance; no fuzzy identity guesses. */
object QuickAttendanceParser {
    private val datePattern = Regex("(\\d{1,4})[/.\\-](\\d{1,2})[/.\\-](\\d{1,4})")
    private val numbered = Regex("^\\s*\\d+\\s*[-.،):–—]\\s*(.+)$")
    private val header = Regex("^(.+?)\\s*[:：]?\\s*\\(?\\s*(\\d+)\\s*\\)?$")
    private val arabicName = Regex("^[\\p{IsArabic} ]+$")
    fun normalize(text: String): String = text.map { c ->
        when (c) {
            in '٠'..'٩' -> '0' + (c - '٠')
            in '۰'..'۹' -> '0' + (c - '۰')
            'أ', 'إ', 'آ', 'ٱ' -> 'ا'
            'ى' -> 'ي'
            else -> c
        }
    }.joinToString("").replace(Regex("[\\u0640\\u064B-\\u065F\\u0670\\u200B-\\u200F\\u202A-\\u202E\\u2066-\\u2069*]"), "")
        .replace(Regex("\\s+"), " ").trim()

    fun statusKey(text: String): String = normalize(text).removePrefix("ال").trim()
    fun matchingStatuses(label: String, statuses: List<AttendanceStatus>): List<AttendanceStatus> =
        statuses.filter { !it.isArchived && !it.isSmartPending && statusKey(it.name) == statusKey(label) }

    fun matchesName(input: String, fullName: String): Boolean {
        val a = normalize(input).split(' ').filter { it.isNotEmpty() }
        val b = normalize(fullName).split(' ').filter { it.isNotEmpty() }
        if (a.size < 2 || a.size > b.size) return false
        if (a == b) return true
        // Short names must retain first and family name; interior tokens match in order.
        if (a.first() != b.first() || a.last() != b.last()) return false
        var pos = 1
        for (part in a.drop(1).dropLast(1)) {
            while (pos < b.lastIndex && b[pos] != part) pos++
            if (pos >= b.lastIndex) return false
            pos++
        }
        return true
    }

    fun parse(raw: String, statuses: List<AttendanceStatus>): QuickParsedText {
        if (raw.length > 100_000) throw DomainException("النص كبير جدا؛ قسم الكشف إلى أجزاء")
        var date: LocalDate? = null
        var label: String? = null
        var expected: Int? = null
        var count = 0
        val entries = mutableListOf<QuickTextEntry>()
        val warnings = mutableListOf<String>()
        fun closeSection() {
            if (count > 0 && expected != null && count != expected) warnings.add("$label: العدد المعلن $expected، الأسماء المستخرجة $count")
            label = null; expected = null; count = 0
        }
        for ((index, original) in raw.lines().withIndex()) {
            val line = normalize(original)
            if (line.isBlank()) continue
            if (line.startsWith("التاريخ") || line.startsWith("تاريخ")) {
                closeSection()
                val m = datePattern.findAll(line).toList().singleOrNull() ?: throw DomainException("تاريخ غير واضح في السطر ${index + 1}")
                val (x,y,z) = m.destructured
                val parsed = try { if (x.length == 4) LocalDate.of(x.toInt(),y.toInt(),z.toInt()) else if (z.length == 4) LocalDate.of(z.toInt(),y.toInt(),x.toInt()) else throw IllegalArgumentException() } catch (_: Exception) { throw DomainException("تاريخ غير صالح في السطر ${index + 1}") }
                if (date != null && date != parsed) throw DomainException("يوجد أكثر من تاريخ مختلف في النص")
                date = parsed; continue
            }
            if (line.startsWith("اليوم:") || line.startsWith("اليوم :") || line.startsWith("التمام ") || line.startsWith("القوه") || line.startsWith("القوة")) { closeSection(); continue }
            val num = numbered.matchEntire(line)
            if (num != null) {
                val name = num.groupValues[1].trim()
                if (label == null) throw DomainException("اسم دون عنوان حالة في السطر ${index + 1}")
                entries.add(QuickTextEntry(index + 1, label!!, name)); count++; continue
            }
            val h = header.matchEntire(line)
            val possible = (h?.groupValues?.get(1) ?: line.trimEnd(':','：')).trim().trimEnd(':','：').trim()
            if (h != null || line.endsWith(':') || line.endsWith('：') || matchingStatuses(possible,statuses).isNotEmpty()) {
                closeSection(); label = possible; expected = h?.groupValues?.get(2)?.toIntOrNull(); continue
            }
            val name = line.trimStart('-', '•', '–', ' ').trim()
            if (label != null && arabicName.matches(name) && name.split(' ').size >= 2) {
                entries.add(QuickTextEntry(index + 1, label!!, name)); count++
            } else {
                closeSection(); warnings.add("سطر غير مفهوم ${index + 1}: $line")
            }
        }
        closeSection()
        if (entries.isEmpty()) throw DomainException("لم يتم العثور على أسماء تحت عناوين الحالات")
        if (entries.size > 500) throw DomainException("الحد التقني للمعاينة 500 اسم؛ قسم الكشف")
        return QuickParsedText(date?.toString() ?: throw DomainException("التاريخ مطلوب في النص"), entries, warnings)
    }
}
