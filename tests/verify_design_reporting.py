"""04F source contracts; Android UI rendering remains a device acceptance test."""
from pathlib import Path
import unittest
UI = Path(__file__).resolve().parents[1] / 'app/src/main/java/com/altamam/app/ui'
REPORT = (UI / 'ReportsActivity.kt').read_text()
CALENDAR = (UI / 'CalendarAnalyticsActivity.kt').read_text()

class ReportingDesign(unittest.TestCase):
    def test_responsive_period_controls_use_same_callbacks(self):
        for source in (REPORT, CALENDAR):
            self.assertIn('maxWidth < 340.dp || LocalDensity.current.fontScale >= TamamDesignTokens.largeFontScale', source)
        for value in ('from', 'to'):
            self.assertEqual(REPORT.count(f'refreshReportEmployeeSelection({value} = it)'), 2)
        for date, callback in (('from', 'onFrom'), ('to', 'onTo')):
            self.assertEqual(CALENDAR.count(f'TamamDateButton({date}, onSelected = {callback}'), 2)
    def test_reports_lazy_selection_and_preview(self):
        s = REPORT.split('private fun ReportScreen()', 1)[1].split('private fun refreshReportEmployeeSelection', 1)[0]
        for token in ('LazyColumn(Modifier.weight(1f)', 'itemsIndexed(visibleEmployees, key = { _, emp -> emp.id })', 'model.toggleAll()', 'model.select(emp.id, checked)', 'enabled && selectedIds.isNotEmpty()', 'generateAndPreview()', 'state.reportPreview == null && renderedPdf == null', 'المحدد: ${selectedIds.size} من ${employees.size}', 'لا توجد أسماء متاحة للفترة المحددة'):
            self.assertIn(token, s)
    def test_pdf_preview_retains_native_renderer_and_session(self):
        for token in ('LocalConfiguration.current.screenHeightDp.dp * 0.32f', 'LocalConfiguration.current.screenHeightDp.dp * 0.40f', 'requestedPageIndex + 1', 'loadPage(pdf, requestedPageIndex)', 'PdfRenderer(descriptor)', 'page.render(bitmap', 'SecureFlagPolicy.SecureOn', 'launchPdfExport(pdf.snapshot)', 'ownerValid(pdf.snapshot)', 'rep.historicalIdentityPeriods'):
            self.assertIn(token, REPORT)
    def test_calendar_keeps_historical_colors_and_week_alignment(self):
        self.assertEqual(CALENDAR.count('DateUtils.calendarWeeks(month)'), 2)
        for token in ('it.colorHex', 'it.textColorHex', 'readableForeground(fg, bg)', 'contentDescription = description', '"!" -> "سجل ناقص"', '"…" -> "يوم مستقبلي"', '"·" -> "شفت آخر"', '"-" -> "خارج القوة"', 'r.outsideSelectedShiftDays'):
            self.assertIn(token, CALENDAR)
    def test_comparison_labels_and_all_counts(self):
        for token in ('ComparisonValue("الأولى", a', 'ComparisonValue("الثانية", b', 'summary.missingEligibleDays', 'comparison.missingEligibleDays', 'summary.pendingDays', 'comparison.pendingDays', 'customA', 'customB', 'DayBadge(st.symbol, st', 'firstByShift', 'secondByShift', 'repo.getAnalytics(aStart, aEnd, shift, employee)', 'repo.getAnalytics(bStart, bEnd, shift, employee)'):
            self.assertIn(token, CALENDAR)
        self.assertNotIn('نسبة الحضور', CALENDAR)
        self.assertNotIn('attendanceRate', CALENDAR)

    def test_ui05_report_selection_and_preview_style(self):
        for token in ('TamamSectionHeader("فترة التقرير"', 'TamamSectionHeader("اختيار الأفراد"',
                      'color = if (emp.id in selectedIds)', 'TamamSectionHeader("المحدد:',
                      'TamamEmptyState("لا توجد أسماء', 'contentColor = MaterialTheme.colorScheme.onPrimaryContainer'):
            self.assertIn(token, REPORT)
        self.assertIn('itemsIndexed(reports, key = { index, _ -> index }) { _, rep -> TamamCard { Text(reportText(rep)) } }', REPORT)

    def test_ui05_comparison_uses_shared_pair_scale_and_responsive_layout(self):
        for token in ('val scale = maxOf(a, b, 0)', 'if (scale > 0) (value.toFloat() / scale).coerceIn(0f, 1f) else 0f',
                      'maxWidth < 280.dp || LocalDensity.current.fontScale >= TamamDesignTokens.largeFontScale',
                      'Text(value.toString()', 'if (fraction > 0f)', 'الأشرطة تقارن العدد داخل كل بند فقط.'):
            self.assertIn(token, CALENDAR)
        for period, value, first in [('الأولى', 'a', 'true'), ('الثانية', 'b', 'false')]:
            for modifier in ('Modifier.fillMaxWidth()', 'Modifier.weight(1f)'):
                self.assertIn(f'ComparisonValue("{period}", {value}, {modifier}, scale = scale, first = {first})', CALENDAR)

    def test_ui05_calendar_headers_preserve_week_order(self):
        header = CALENDAR.split('private fun CalendarWeekdayHeader()', 1)[1].split('private fun EmployeeCalendar', 1)[0]
        for token in ('listOf("س", "ح", "ن", "ث", "ر", "خ", "ج")', 'Modifier.weight(1f)',
                      'MaterialTheme.colorScheme.primaryContainer', 'MaterialTheme.colorScheme.onPrimaryContainer'):
            self.assertIn(token, header)
        self.assertEqual(CALENDAR.count('DateUtils.calendarWeeks(month)'), 2)

if __name__ == '__main__': unittest.main()
