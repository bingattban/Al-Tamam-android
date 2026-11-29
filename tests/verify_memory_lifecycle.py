import unittest
from pathlib import Path
P = Path(__file__).resolve().parents[1] / 'app/src/main/java/com/altamam/app'
class MemoryLifecycle(unittest.TestCase):
    def test_read_pool_used_and_non_interrupting_cancellation(self):
        self.assertIn('ReadTaskExecutor(2,', (P/'util/AppExecutors.kt').read_text())
        for name in ['HomeViewModel', 'MonthlyRosterViewModel']:
            self.assertIn('.cancel(false)', (P/f'ui/state/{name}.kt').read_text())
        self.assertIn('if (isCancelled) this@ReadTaskExecutor.remove(this)', (P/'util/ReadTaskExecutor.kt').read_text())
    def test_closed_queue_releases_waiting_actions(self):
        s=(P/'util/LifecycleTaskQueue.kt').read_text()
        self.assertIn('waiting.forEach { discard(it) }',s)
        self.assertIn('waiting.clear()',s)
        self.assertIn('action.also { action = null }',s)
        self.assertNotIn('shutdownNow()',s)
    def test_pdf_undelivered_resources_released(self):
        s=(P/'ui/ReportsActivity.kt').read_text()
        page=s.split('private fun loadPage(',1)[1].split('@Composable',1)[0]
        self.assertIn('previewTasks.submitLatest("pdf-page") {',page)
        self.assertIn('allocated?.recycle()',page)
        self.assertIn('result.getOrNull()?.recycle()',page)
        self.assertIn('renderedPdf === pdf && ownerValid(pdf.snapshot)',page)
        self.assertEqual(page.count('requirePdfAccess(pdf.snapshot)'), 2)
        self.assertNotIn('pageBitmap?.recycle()',s)
        preview=s.split('private fun showRenderedPdfPreview(',1)[1].split('private fun <T>',1)[0]
        self.assertIn('catch (e: Throwable) { tmp.delete(); throw e }',preview)
        self.assertIn('val checkAccess: () -> Unit = { requirePdfAccess(snapshot); Unit }',preview)
        self.assertRegex(preview, r'val count = withPdfRenderer\(tmp\) \{ it\.pageCount \}\n\s+checkAccess\(\)')
        guard=s.split('private fun requirePdfAccess(',1)[1].split('private val exportPdfLauncher',1)[0]
        for token in ('if (fileScreenClosed)', 'repo.requireActiveSession()', 'current.sessionOwnerId != snapshot.userId', 'current.authVersion != snapshot.authVersion'):
            self.assertIn(token, guard)

    def test_startup_cleanup_excludes_current_process_files(self):
        app=(P/'AlTamamApp.kt').read_text()
        transfer=(P/'util/GuardedFileTransfer.kt').read_text()
        self.assertIn('GuardedFileTransfer.cleanupStale(cacheDir)',app)
        self.assertIn('!name.startsWith(previewPrefix)',transfer)
        self.assertIn('!name.startsWith(exportPrefix)',transfer)
        self.assertIn('File.createTempFile(exportPrefix',transfer)
        self.assertIn('File.createTempFile(GuardedFileTransfer.previewPrefix', (P/'ui/ReportsActivity.kt').read_text())

    def test_latest_queue_only_used_for_supersedable_reads(self):
        queue=(P/'util/LifecycleTaskQueue.kt').read_text()
        self.assertIn('worker as? ThreadPoolExecutor', queue)
        self.assertIn('waiting.filter { it.key == key }', queue)
        self.assertLess(queue.index('worker.execute(entry)'), queue.index('superseded.forEach'))
        base=(P/'ui/BaseAuthActivity.kt').read_text()
        self.assertIn('if (latestKey == null) worker.submit(action) else worker.submitLatest(latestKey, action)',base)
        expected={'BaseAuthActivity.kt':['reminder-popup'], 'MainActivity.kt':['smart-notifications'], 'PersonnelActivity.kt':['personnel-search'], 'ReportsActivity.kt':['report-selection'], 'CalendarAnalyticsActivity.kt':['calendar','calendar','analytics']}
        import re
        for path in (P/'ui').glob('*.kt'):
            self.assertEqual(re.findall(r'latestKey = "([^"]+)"',path.read_text()),expected.get(path.name,[]),path.name)

    def test_export_generation_access_is_mandatory_and_wired(self):
        excel=(P/'util/ExcelHelper.kt').read_text().split('fun exportMonthlyRosterToXlsx(',1)[1].split('private fun normalizeRgb',1)[0]
        pdf=(P/'util/PdfReportExporter.kt').read_text().split('fun exportReportsToPdf(',1)[1]
        for export in (excel,pdf):
            self.assertIn('checkAccess: () -> Unit',export)
            self.assertNotIn('checkAccess: () -> Unit =',export)
            self.assertIn(') {\n        checkAccess()',export)
        self.assertEqual(excel.count('if (index % 16 == 0) checkAccess()'),2)
        self.assertIn('if (idx % 16 == 0) checkAccess()',pdf)
        self.assertIn('fun nextPage() {\n            checkAccess()',pdf)
        self.assertIn('GuardedFileTransfer.guardedOutput(outputStream, checkAccess)',pdf)
        self.assertIn('document.writeTo(guardedOutput)\n        guardedOutput.flush()\n        checkAccess()',pdf)
        self.assertIn('ExcelHelper.exportMonthlyRosterToXlsx(out, snapshot.month, allRows, snapshot.shiftLabel, checkAccess)', (P/'ui/MonthlyRosterFragment.kt').read_text())
        self.assertEqual((P/'ui/ReportsActivity.kt').read_text().count('PdfReportExporter.exportReportsToPdf(this, it, snapshot.reports, user.fullName, checkAccess)'),2)

    def test_pdf_close_revokes_pending_and_running_page_access(self):
        s=(P/'ui/ReportsActivity.kt').read_text()
        self.assertIn('@Volatile private var pagePreviewOwner: RenderedPdf? = null',s)
        self.assertIn('pagePreviewOwner = pdf\n                    renderedPdf = pdf',s)
        page=s.split('private fun loadPage(',1)[1].split('@Composable',1)[0]
        guard='if (pagePreviewOwner !== pdf)'
        self.assertEqual(page.count(guard),3)
        self.assertLess(page.index(guard),page.index('withPdfRenderer(pdf.file)'))
        self.assertLess(page.index(guard,page.index('withPdfRenderer(pdf.file)')),page.index('Bitmap.createBitmap'))
        self.assertGreater(page.rindex(guard),page.index('page.render(bitmap'))
        close=s.split('private fun closeRenderedPdf()',1)[1].split('override fun onDestroy()',1)[0]
        self.assertLess(close.index('pagePreviewOwner = null'),close.index('previewTasks.cancelLatest("pdf-page")'))
        self.assertLess(close.index('previewTasks.cancelLatest("pdf-page")'),close.index('pdfFile.delete()'))

    def test_camera_capture_cleanup_is_process_scoped_and_nonfatal(self):
        app=(P/'AlTamamApp.kt').read_text()
        transfer=(P/'util/GuardedFileTransfer.kt').read_text()
        daily=(P/'ui/DailyAttendanceActivity.kt').read_text()
        self.assertIn('GuardedFileTransfer.createCameraCapture(cacheDir)',daily)
        self.assertNotIn('listFiles()',daily)
        self.assertIn('File.createTempFile(cameraPrefix',transfer)
        self.assertIn('!name.startsWith(cameraPrefix)',transfer)
        cleanup=app.split('rolloverExecutor.execute {',1)[1].split('requestRolloverCatchUp()',1)[0]
        self.assertIn('GuardedFileTransfer.cleanupStaleCamera(cacheDir)',cleanup)
        self.assertEqual(cleanup.count('catch (failure: Exception)'),2)
        self.assertNotIn('throw failure',cleanup)
        self.assertIn('cleanupCamera(); imageTarget = null',daily.split('override fun onDestroy()',1)[1])

    def test_ocr_requires_current_session_at_expensive_boundaries(self):
        source=(P/'util/AttendanceImageOcr.kt').read_text()
        self.assertIn('checkAccess: () -> Unit',source)
        self.assertIn('synchronized(lock) {\n        checkAccess()',source)
        self.assertLess(source.index('checkAccess()',source.index('for (language')),source.index('ImageDecoder.decodeBitmap'))
        self.assertIn('checkAccess()\n            val tess = TessBaseAPI()',source)
        self.assertIn('checkAccess()\n                val text = tess.getUTF8Text().orEmpty().trim()\n                checkAccess()',source)
        self.assertIn('AttendanceImageOcr.recognize(applicationContext, uri) { repo.requireActiveSession(); Unit }',(P/'ui/DailyAttendanceActivity.kt').read_text())
