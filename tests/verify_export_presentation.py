from pathlib import Path
import unittest

APP = Path(__file__).resolve().parents[1] / 'app/src/main/java/com/altamam/app'

class ExportPresentationTests(unittest.TestCase):
    def test_export_names_from_snapshot(self):
        self.assertIn('exportExcelLauncher.launch(ExportPresentation.monthlyFileName(snapshot.month))', (APP/'ui/MonthlyRosterFragment.kt').read_text())
        self.assertIn('exportPdfLauncher.launch(ExportPresentation.reportFileName(reports))', (APP/'ui/ReportsActivity.kt').read_text())

    def test_pdf_mirrors_physical_cells_without_mirroring_text(self):
        source = (APP/'util/PdfReportExporter.kt').read_text()
        self.assertIn('val x = ExportPresentation.rtlLeft(contentWidth.toFloat(), logicalX, width)', source)
        self.assertIn('canvas.translate(x + 5', source)
        self.assertNotIn('canvas.scale(-', source)

    def test_excel_grid_explicit(self):
        source = (APP/'util/ExcelHelper.kt').read_text()
        self.assertIn('rightToLeft="1" showGridLines="1"', source)
        self.assertIn('readingOrder="2"', source)
        self.assertIn('if (st == null) 2 else customStyleIndices[statusPalette(st)] ?: 2', source)
