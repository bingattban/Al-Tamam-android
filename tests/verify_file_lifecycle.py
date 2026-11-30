from pathlib import Path
import unittest
P = Path(__file__).resolve().parents[1] / 'app/src/main/java/com/altamam/app'
class FileLifecycleChecks(unittest.TestCase):
    def test_excel_staged_export_and_lifecycle(self):
        s = (P/'ui/MonthlyRosterFragment.kt').read_text()
        self.assertIn('GuardedFileTransfer.staged(ctx.cacheDir', s)
        self.assertIn('GuardedFileTransfer.copy(it, out, checkAccess)', s)
        self.assertIn('enabled = loaded && !exportBusy', s)
        self.assertIn('generation != exportGeneration', s)
        self.assertIn('exportGeneration++', s.split('override fun onDestroyView()',1)[1])
    def test_monthly_export_cancels_pending_io_without_interrupting_admitted_work(self):
        s = (P/'ui/MonthlyRosterFragment.kt').read_text()
        self.assertIn('exportTask = AlTamamApp.instance.executors.submitIo', s)
        destroy = s.split('override fun onDestroyView()',1)[1]
        self.assertLess(destroy.index('exportGeneration++'), destroy.index('exportTask?.cancel(false)'))
        self.assertLess(destroy.index('exportTask?.cancel(false)'), destroy.index('exportTask = null'))
        delivery = s.split('executors.postMain {',1)[1].split('override fun onCreateView',1)[0]
        self.assertLess(delivery.index('generation != exportGeneration'), delivery.index('exportTask = null'))
        pool = (P/'util/AppExecutors.kt').read_text()
        self.assertIn('ioExecutor: ExecutorService = ReadTaskExecutor(2, namedFactory("altamam-io"))', pool)

    def test_pdf_export_and_preview(self):
        s = (P/'ui/ReportsActivity.kt').read_text()
        self.assertNotIn('\n        Thread {', s)
        self.assertIn('previewTasks.submit {', s)
        self.assertIn('previewTasks.close()', s)
        self.assertIn('GuardedFileTransfer.staged(cacheDir', s)
        self.assertIn('GuardedFileTransfer.copy(it, out, checkAccess)', s)
    def test_backup_lifecycle_and_restore_boundary(self):
        s = (P/'ui/BackupActivity.kt').read_text()
        self.assertNotIn('\n        Thread {', s)
        self.assertEqual(s.count('fileTasks.submit {'), 5)
        self.assertIn('fileTasks.close()', s)
        self.assertIn('GuardedFileTransfer.copy(it, out) { requireFileAccess(owner) }', s)
        restore = s.split('private fun executeRestore(',1)[1].split('override fun onCreate',1)[0]
        self.assertIn('requireOwner(owner)', restore)
        self.assertIn('repo.restoreEncryptedBackup', restore)
        self.assertNotIn('requireFileAccess', restore)
