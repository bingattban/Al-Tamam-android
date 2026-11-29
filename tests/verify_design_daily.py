"""04C source contracts; Android rendering still requires a device."""
import unittest
from pathlib import Path
UI=Path(__file__).resolve().parents[1]/'app/src/main/java/com/altamam/app/ui'
SOURCE=(UI/'DailyAttendanceActivity.kt').read_text()
SCREEN=SOURCE.split('private fun DailyScreen()',1)[1].split('private fun showQuickAttendance()',1)[0]
class DailyDesign(unittest.TestCase):
    def test_sections(self):
        for text in ('TamamSectionHeader("إعداد التمام")','TamamSectionHeader("البحث وتحديد الأفراد")','أسماء القوة (${filtered.size} من ${allEmployees.size})','المحددون: $count','خارج البحث: $hiddenSelected','onValueChange = model::search'):
            self.assertIn(text,SCREEN)
    def test_status_palette(self):
        for text in ('TamamStatusPill(', 'Color(UiHelper.parseColorSafe(it.colorHex))','Color(UiHelper.parseColorSafe(it.textColorHex, android.graphics.Color.WHITE))'):
            self.assertIn(text,SCREEN)
    def test_adaptive_pairs(self):
        for text in ('maxWidth < 360.dp || LocalDensity.current.fontScale >= TamamDesignTokens.largeFontScale','first(Modifier.fillMaxWidth())','second(Modifier.fillMaxWidth())','first(Modifier.weight(1f))','second(Modifier.weight(1f))','onSelected = model::startDate','onSelected = model::endDate','onClick = { handleApproveClick() }','معاينة الاعتماد','enabled = enabled && status != null && count > 0'):
            self.assertIn(text,SCREEN)
        self.assertEqual(SCREEN.count('DailyAdaptivePair('),4)
    def test_employee_rows(self):
        for text in ('itemsIndexed(filtered, key = { _, emp -> emp.id })','enabled = enabled && scopeShift == null','Text("الشفت: ${emp.shiftName}"','disabledContainerColor = rowColor','model.selectEmployee(emp.id, chosen)'):
            self.assertIn(text,SCREEN)
        card=SCREEN.split('itemsIndexed(filtered',1)[1].split('            Surface(',1)[0]
        self.assertNotIn('maxLines = 1',card)
        self.assertNotIn('TamamStatusPill(',card)
    def test_scope_and_preview(self):
        for text in ('allEmployees.count { it.shiftId == scopeShift }','وليس نتائج البحث فقط','model.selectFullShift(shift.id)','model.selectFullShift(null)','model.clearSelection()','عرض المحددين'):
            self.assertIn(text,SCREEN)
        for text in ('repo.previewDailyApproval(', 'executeApprove(request, preview.signature)','expectedPreviewSignature = signature','expectedGroupEmployeeIds = if (scopeShiftId != null) empIds else null','model.cancelPreview(request)'):
            self.assertIn(text,SOURCE)
    def test_ui03_review_and_selection_presentation(self):
        for token in ('Surface(color = ext.headerBg, contentColor = ext.headerContent',
                      'TamamSectionHeader("المحددون: $count", iconRes = R.drawable.ic_tamam_check)',
                      'heightIn(min = TamamDesignTokens.rosterRowMinHeight)', 'underlay = ext.headerBg'):
            self.assertIn(token, SCREEN)
        quick = (UI/'QuickAttendanceDialog.kt').read_text()
        for token in ('TamamSectionHeader("نتيجة المعاينة")', 'ext.successContainer, ext.success',
                      'ext.warningContainer, ext.warning', 'row.issue != null && !row.excluded',
                      'enabled = !busy && preview?.canCommit == true'):
            self.assertIn(token, quick)
        correction = (UI/'CorrectionActivity.kt').read_text()
        for token in ('TamamSectionHeader("الفرد والفترة")', 'TamamBanner("ضوابط الاستدراك"',
                      'TamamSectionHeader("الحالات المقيدة حاليا")', 'TamamSectionHeader("الحالة الجديدة والسبب")',
                      'onClick = { previewCorrection() }'):
            self.assertIn(token, correction)

if __name__=='__main__': unittest.main()
