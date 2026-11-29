"""Source guards for the opt-in SQLCipher probe; no claim of Android execution."""
import unittest
from pathlib import Path
ROOT = Path(__file__).resolve().parents[1]
APP = ROOT/'app'
MAIN = APP/'src/main/java/com/altamam/app'
PROBE = APP/'src/sqlcipherProbe/java/com/altamam/app/SqlcipherProbeInstrumentation.kt'

class CipherProbe(unittest.TestCase):
    def test_opt_in_test_only_dependencies(self):
        s = (APP/'build.gradle.kts').read_text()
        self.assertIn('providers.gradleProperty("sqlcipherProbe").orNull == "true"',s)
        self.assertIn('if (sqlcipherProbe) {\n        androidTestImplementation("net.zetetic:sqlcipher-android:4.17.0@aar")',s)
        self.assertIn('else "com.altamam.app.FoundationInstrumentation"',s)
        self.assertNotIn('implementation("net.zetetic',s)

    def test_no_production_activation(self):
        for p in MAIN.rglob('*.kt'):
            if p.name not in ('DatabaseKeyEnvelope.kt','DatabaseKeyStore.kt'):
                self.assertNotIn('DatabaseKeyStore(',p.read_text(),str(p))
                self.assertNotIn('net.zetetic.database.sqlcipher',p.read_text(),str(p))

    def test_key_store_fail_closed(self):
        s = (MAIN/'security/DatabaseKeyStore.kt').read_text()
        self.assertIn('context.noBackupFilesDir',s)
        self.assertIn('StandardCopyOption.ATOMIC_MOVE',s)
        self.assertIn('out.fd.sync()',s)
        self.assertIn('handle.channel.lock()',s)
        self.assertIn('!entryExists(envelope)',s)
        self.assertIn('LinkOption.NOFOLLOW_LINKS',s)
        self.assertIn('wrappingKey(false)',s.split('fun loadExisting()',1)[1])
        self.assertNotIn('wrappingKey(true)',s.split('fun loadExisting()',1)[1])

    def test_key_publication_durability(self):
        s = (MAIN/'security/DatabaseKeyStore.kt').read_text()
        creation = s.split('fun createForNewDatabase',1)[1].split('fun loadExisting',1)[0]
        self.assertLess(creation.index('publishDatabaseKeyEnvelope(envelope, wrapped)'), creation.index('\n            dataKey'))
        self.assertIn('dataKey.fill(0)', creation)
        publication = s.split('internal fun publishDatabaseKeyEnvelope',1)[1]
        self.assertLess(publication.index('out.fd.sync()'), publication.index('Files.move'))
        self.assertLess(publication.index('Files.move'), publication.index('syncDatabaseKeyLocation(envelope, syncDirectory)'))
        recovery = s.split('fun loadExisting()',1)[1].split('companion object',1)[0]
        self.assertLess(recovery.index('syncDatabaseKeyLocation(envelope)'), recovery.index('DatabaseKeyEnvelope.unwrap'))

    def test_probe_is_disposable_and_validates(self):
        s = PROBE.read_text()
        for token in ['probe_${UUID.randomUUID()}','AlTamamDbHelper(ctx, name)', "sqlcipher_export('main','original')", 'snapshot(db, "main") == expected','digestFile(source).contentEquals(sourceBefore)','PRAGMA cipher_integrity_check','PRAGMA foreign_key_check','PRAGMA integrity_check','sqlite_sequence','wrongFile','store.loadExisting()','ctx.deleteDatabase(name)']:
            self.assertIn(token,s)
        self.assertNotIn('altamam_local.db',s)
        self.assertNotIn('e.message',s)

    def test_probe_uses_current_schema_and_real_reminders(self):
        s = PROBE.read_text()
        self.assertIn('PRAGMA main.user_version = ${AlTamamDbHelper.DB_VERSION}', s)
        self.assertEqual(s.count('it.getInt(0) == AlTamamDbHelper.DB_VERSION'), 2)
        self.assertIn('INSERT INTO reminder_notes', s)
        self.assertEqual(s.count('INSERT INTO reminder_deliveries'), 2)
