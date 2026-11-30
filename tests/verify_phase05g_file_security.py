import unittest
from pathlib import Path

P = Path(__file__).resolve().parents[1] / 'app/src/main/java/com/altamam/app'

class FileSecurityChecks(unittest.TestCase):
    def test_excel_input_bound_to_session_and_screen(self):
        s = (P/'ui/ExcelImportActivity.kt').read_text()
        read = s.split('val checkAccess: () -> Unit = {', 1)[1].split('}, onResult', 1)[0]
        self.assertIn('if (importScreenClosed)', read)
        self.assertIn('repo.requireActiveSession()', read)
        self.assertIn('current.sessionOwnerId == owner.first && current.authVersion == owner.second', read)
        self.assertIn('GuardedFileTransfer.guardedInput(input, checkAccess).buffered(64 * 1024)', read)
        self.assertLess(read.index('checkAccess()'), read.index('contentResolver.openInputStream(uri)'))
        self.assertLess(read.rindex('checkAccess()'), read.index('repo.previewExcelImport(rawRows)'))
        self.assertIn('importScreenClosed = true', s.split('override fun onDestroy()', 1)[1])

    def test_backup_provider_read_guard_and_size_limit(self):
        s = (P/'ui/BackupActivity.kt').read_text().split('private val openBackupLauncher',1)[1].split('private fun passTitle',1)[0]
        self.assertIn('GuardedFileTransfer.readBounded(input, 64 * 1024 * 1024,', s)
        self.assertIn('limitError = { DomainException(', s)
        self.assertIn('{ requireFileAccess(owner) }', s)
        self.assertLess(s.index('requireFileAccess(owner)'), s.index('contentResolver.openInputStream(uri)'))
        self.assertLess(s.rindex('requireFileAccess(owner)'), s.index('repo.verifyBackup(bytes, work.pass)'))

    def test_file_buffers_cleared_in_finally(self):
        s = (P/'util/GuardedFileTransfer.kt').read_text()
        bounded = s.split('fun readBounded(',1)[1].split('fun copy(',1)[0]
        copy = s.split('fun copy(',1)[1]
        self.assertIn('count > maxBytes - total', bounded)
        self.assertIn('finally {\n            buffer.fill(0)\n            chunks.forEach { it.fill(0) }', bounded)
        self.assertIn('finally {\n            buffer.fill(0)', copy)
        read = s.split('override fun read(bytes: ByteArray, offset: Int, length: Int)', 1)[1].split('override fun available()', 1)[0]
        self.assertLess(read.index('if (length == 0) return 0'), read.index('super.read(bytes, offset, length)'))
        self.assertIn('if (count == 0) throw IOException', read)
        self.assertIn('if (count < -1 || count > length)', read)
        self.assertIn('bytes.fill(0, offset, offset + length)', read)
        self.assertLess(read.index('bytes.fill(0, offset, offset + length)'), read.index('throw failure'))

    def test_backup_buffer_ownership_and_cleanup(self):
        activity = (P/'ui/BackupActivity.kt').read_text()
        model = (P/'ui/state/BackupViewModel.kt').read_text()
        export = activity.split('private val createBackupLauncher',1)[1].split('private val openBackupLauncher',1)[0]
        preview = activity.split('private val openBackupLauncher',1)[1].split('private fun passTitle',1)[0]
        restore = activity.split('private fun executeRestore',1)[1].split('override fun onCreate',1)[0]
        self.assertIn('finally { bytes.fill(0) }', export)
        self.assertIn('catch (failure: Throwable)', preview)
        self.assertIn('finally { if (!retained) bytes.fill(0) }', preview)
        self.assertIn('retained = model.previewRestore', preview)
        self.assertIn('finally { bytes.fill(0) }', restore)
        self.assertIn('restoreBytes?.fill(0)', model.split('private fun resetOperation()',1)[1])
        self.assertIn('restoreBytes = null; restorePassphrase = ""', model.split('fun beginRestore',1)[1])

    def test_external_file_access_remains_explicit(self):
        root = P.parents[3]
        manifest = (root/'AndroidManifest.xml').read_text()
        self.assertNotIn('MANAGE_EXTERNAL_STORAGE', manifest)
        self.assertNotIn('READ_EXTERNAL_STORAGE', manifest)
        self.assertNotIn('WRITE_EXTERNAL_STORAGE', manifest)
        self.assertIn('android:allowBackup="false"', manifest)
        self.assertIn('FLAG_SECURE', (P/'ui/BaseAuthActivity.kt').read_text())

if __name__ == '__main__': unittest.main()
