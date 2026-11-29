"""Source and boundary regression checks for monthly roster pagination and shared scroll."""
from pathlib import Path
import re
import unittest

UI = Path(__file__).resolve().parents[1] / 'app/src/main/java/com/altamam/app/ui/MonthlyRosterFragment.kt'

VM = UI.parent / "state/MonthlyRosterViewModel.kt"

class MonthlyRoster50(unittest.TestCase):
    def test_page_size_and_boundary_model(self):
        s = UI.read_text()
        v = VM.read_text()
        size = int(re.search(r'internal const val MONTHLY_PAGE_SIZE = (\d+)', v).group(1))
        self.assertIn('private val pageSize = MONTHLY_PAGE_SIZE', s)
        self.assertIn('private val pageSize = MONTHLY_PAGE_SIZE', v)
        self.assertEqual(size, 50)
        self.assertIn('val first = page * pageSize', s)
        self.assertIn('val rows = currentRows', s)
        self.assertIn('filters.copy(page = rows.page)', v)
        self.assertIn('enabled = first + pageSize < totalCount', s)
        self.assertIn('enabled = page > 0', s)
        self.assertIn('if (rows.isNotEmpty())', s)
        # Model the source slicing and navigation boundaries, including empty and partial pages.
        for count in (0, 1, 49, 50, 51, 99, 100, 101, 499, 500, 501, 1000):
            pages = [list(range(count))[first:first+size] for first in range(0, count, size)]
            self.assertEqual([n for p in pages for n in p], list(range(count)))
            for i, p in enumerate(pages):
                self.assertTrue(1 <= len(p) <= size)
                self.assertEqual((i+1)*size < count, i+1 < len(pages))
    def test_one_scroll_owner_and_pinned_geometry(self):
        s = UI.read_text()
        self.assertEqual(s.count('horizontalScroll(horizontal)'), 1)
        self.assertIn('Column(Modifier.fillMaxSize().horizontalScroll(horizontal).width(tableWidth))', s)
        self.assertIn('days * 34.dp.roundToPx()', s)
        self.assertLess(s.index('// Fixed header:'), s.index('key(page)'))
        self.assertLess(s.index('key(page)'), s.index('LazyColumn('))
        self.assertEqual(s.count('.pinnedName(horizontal, prefixPx)'), 2)
        self.assertIn('remember(st.colorHex, st.textColorHex)', s)
    def test_export_keeps_all_filtered_rows_not_page(self):
        s = UI.read_text()
        v = VM.read_text()
        self.assertIn('MonthlyExportSnapshot(selectedMonth, data.filters.selectedShiftId, data.filters.searchQuery, shiftLabel', v)
        self.assertIn('val totalCount: Int = 0', v)
        self.assertIn('snapshot.month, allRows, snapshot.shiftLabel', s)
        self.assertIn('if (resetPage) filters.copy(page = 0)', v)
        self.assertIn('expectedOwner != (user.sessionOwnerId to user.authVersion)', v)
        self.assertIn('generation != queryGeneration', v)

if __name__ == '__main__':
    unittest.main()
