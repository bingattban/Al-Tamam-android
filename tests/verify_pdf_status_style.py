from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[1]
APP = ROOT / 'app/src/main/java/com/altamam/app'

class PdfStatusStyleTests(unittest.TestCase):
    def test_pdf_uses_each_historical_bucket_color(self):
        source = (APP / 'util/PdfReportExporter.kt').read_text()
        buckets = source.split('for ((bucketIndex, bucket) in rep.buckets.withIndex())', 1)[1]
        self.assertIn('PdfStatusStyle.from(bucket.status)', buckets)
        self.assertIn('if (i == 1) style.background else null', buckets)
        self.assertIn('color = style.foreground', buckets)
        self.assertIn('bucket.labelOverride', buckets)
        self.assertIn('ReportDateRanges.group(bucket.individualDates)', buckets)
        self.assertIn('bucket.groupLeaveDaysCount', buckets)
        self.assertNotIn('listStatuses', source)
        self.assertNotIn('codeKey ==', buckets)

    def test_table_pagination_and_reference_layout(self):
        source = (APP / 'util/PdfReportExporter.kt').read_text()
        for expected in ('PAGE_WIDTH = 842', 'PAGE_HEIGHT = 595', '#CCFECC', 'PdfEmployeePagination.place', 'canvas.clipRect(x + 4', 'drawBlock(block, idx + 1)', 'bucket.totalDays.toString()', 'if (idx == reports.lastIndex) addText(block, footer)'):
            self.assertIn(expected, source)

    def test_preview_and_export_share_exporter(self):
        source = (APP / 'ui/ReportsActivity.kt').read_text()
        self.assertEqual(source.count('PdfReportExporter.exportReportsToPdf(this, it, snapshot.reports, user.fullName, checkAccess)'), 2)
        self.assertIn('PdfStatusStyle', (ROOT / 'tests/run_f_phase_checks.sh').read_text())
