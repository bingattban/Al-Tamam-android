"""04D source regression contracts; not a Compose device rendering test."""
from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[1]
UI = ROOT / 'app/src/main/java/com/altamam/app/ui'
SOURCE = (UI / 'MonthlyRosterFragment.kt').read_text()
SCREEN = SOURCE.split('private fun MonthlyScreen()', 1)[1].split('private fun Modifier.pinnedName', 1)[0]

class MonthlyDesign(unittest.TestCase):
    def test_loading_is_not_zero_roster(self):
        self.assertIn('text = if (loaded) "${totalCount} فرد" else if (failure != null) "غير متاح" else "جاري التحميل"', SCREEN)
        self.assertIn('if (!loaded && failure == null)', SCREEN)
        self.assertIn('failure?.let', SCREEN)
    def test_filters_stay_compact_and_explicit(self):
        for token in ('rememberSaveable { mutableStateOf(false) }', 'selectedShiftId != null || searchQuery.isNotBlank()', '"تصفية نشطة"', '"الشفت المحدد"', 'maxLines = 2', 'overflow = TextOverflow.Ellipsis', 'model.changeSearch("")', 'heightIn(max = filtersHeight)'):
            self.assertIn(token, SCREEN)
        self.assertIn('if (searchQuery.isNotBlank())', SCREEN)
    def test_navigation_targets_and_boundaries(self):
        for action, label in (('changeMonth(-1)', 'الشهر السابق'), ('changeMonth(1)', 'الشهر التالي'), ('changePage(-1)', 'الصفحة السابقة'), ('changePage(1)', 'الصفحة التالية')):
            part = SCREEN.split('model.' + action, 1)[1].split(') { Text(', 1)[0]
            self.assertIn('heightIn(min = TamamDesignTokens.actionMinHeight)', part)
            self.assertIn('contentDescription = "' + label + '"', part)
        self.assertIn('enabled = page > 0', SCREEN)
        self.assertIn('enabled = first + pageSize < totalCount', SCREEN)
    def test_header_and_historical_colors(self):
        self.assertIn('maxLines = if (header) 2 else 1', SOURCE)
        self.assertIn('contentDescription = "اليوم الحالي: $text"', SOURCE)
        self.assertIn('highlight = d == todayColumn', SCREEN)
        self.assertIn('remember(st.colorHex, st.textColorHex)', SCREEN)
        self.assertIn('Text(row.fullName,', SCREEN)
        self.assertEqual(SCREEN.count('.pinnedName(horizontal, prefixPx)'), 2)
    def test_export_scope_and_busy(self):
        self.assertIn('التصدير يشمل كامل الكشف المفلتر، وليس الصفحة الحالية فقط.', SCREEN)
        self.assertIn('enabled = loaded && !exportBusy', SCREEN)
        self.assertIn('if (exportBusy) "جاري التصدير" else "تصدير Excel"', SCREEN)
        self.assertIn('getMonthlyRoster(snapshot.month, snapshot.shiftId, snapshot.searchQuery)', SOURCE)
        self.assertIn('snapshot.month, allRows, snapshot.shiftLabel', SOURCE)

    def test_ui03_adaptive_actions(self):
        for token in ('val compactControls = maxWidth < 340.dp || LocalDensity.current.fontScale >= TamamDesignTokens.largeFontScale',
                      'filterAction(Modifier.fillMaxWidth())', 'exportAction(Modifier.fillMaxWidth())',
                      'filterAction(Modifier.weight(1f))', 'exportAction(Modifier.weight(1f))',
                      'if (filterActive) MaterialTheme.colorScheme.primaryContainer else Color.Transparent',
                      'if (d == todayColumn) Modifier.background(MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.35f))'):
            self.assertIn(token, SCREEN)
        self.assertEqual(SCREEN.count('onClick = { requestExport() }'), 1)
        self.assertEqual(SCREEN.count('onClick = { showFilters = !showFilters }'), 1)

if __name__ == '__main__': unittest.main()
