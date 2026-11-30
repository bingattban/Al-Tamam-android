from pathlib import Path
import unittest
P=Path(__file__).resolve().parents[1]/'app/src/main/java/com/altamam/app'
class BackupHardening(unittest.TestCase):
    def test_direct_encryption_cleanup(self):
        s=(P/'security/SecurityUtils.kt').read_text().split('fun encryptBackup(',1)[1].split('fun constantTimeHexEquals',1)[0]
        self.assertIn('cipher.doFinal(plainBytes, 0, plainBytes.size, archive, 36)',s)
        self.assertIn('finally { keyBytes.fill(0) }',s)
        self.assertIn('finally { plainBytes.fill(0) }',s)
    def test_decryption_authentication(self):
        s=(P/'security/SecurityUtils.kt').read_text().split('fun decryptBackup(',1)[1].split('\n}',1)[0]
        self.assertLess(s.index('BackupByteLimits.MAX_ARCHIVE_BYTES'),s.index('pbkdf2('))
        self.assertLess(s.index('cipher.doFinal(encrypted, 36'),s.index('String(plainBytes'))
        self.assertNotIn('encrypted.copyOfRange(36',s)
        self.assertIn('finally { plainBytes.fill(0) }',s)
        self.assertIn('finally { keyBytes.fill(0) }',s)
    def test_private_reads(self):
        s=(P/'data/AlTamamRepository.kt').read_text()
        for method in ('readDailyBackup','readPreRestoreSafetyBackup'):
            body=s.split('override fun '+method+'(',1)[1].split('\n    }',1)[0]
            self.assertIn('BackupByteLimits.readFile(file)',body)
            self.assertEqual(body.count('requireRole(UserRole.SUPER_ADMIN)'),2)
        self.assertIn('BackupByteLimits.readFile(config, min = 29, max = 65536)',(P/'security/DailyBackupStore.kt').read_text())
    def test_shared_limit(self):
        s=(P/'security/BackupByteLimits.kt').read_text()
        self.assertIn('MAX_ARCHIVE_BYTES = 64 * 1024 * 1024',s)
        self.assertLess(s.index('size in min.toLong()..max.toLong()'),s.index('ByteArray(size.toInt())'))
        self.assertIn('MAX_BACKUP_BYTES = BackupByteLimits.MAX_ARCHIVE_BYTES',(P/'data/local/BackupPayloadQueries.kt').read_text())
