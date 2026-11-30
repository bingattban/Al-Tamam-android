"""Source guards and SQLite WAL snapshot reference; not SQLCipher or Android runtime tests."""
import sqlite3
from contextlib import closing
import tempfile
import unittest
from pathlib import Path
ROOT = Path(__file__).resolve().parents[1]
P = ROOT / 'app/src/main/java/com/altamam/app/data/local/AlTamamDbHelper.kt'

class DatabaseProtection(unittest.TestCase):
    def test_corruption_handler_installed(self):
        text = P.read_text()
        self.assertIn('SQLiteOpenHelper(context, databaseName, null, DB_VERSION, PreserveCorruptDatabase)', text)
        handler = text.split('internal object PreserveCorruptDatabase', 1)[1]
        self.assertIn('throw SQLiteDatabaseCorruptException(', handler)
        for action in ['.delete(', '.close(', 'deleteDatabase(', 'execSQL(', 'renameTo(', 'DefaultDatabaseErrorHandler(']:
            self.assertNotIn(action, handler)

    def test_schema_and_wal_policy_unchanged(self):
        text = P.read_text()
        for fragment in ['const val DB_VERSION = 8', 'const val DB_NAME = "altamam_local.db"', 'setWriteAheadLoggingEnabled(true)', 'db.setForeignKeyConstraintsEnabled(true)']:
            self.assertIn(fragment, text)
        self.assertNotIn('override fun onDowngrade', text)
        gradle = (ROOT/'app/build.gradle.kts').read_text()
        self.assertNotIn('implementation("net.zetetic', gradle)
        self.assertIn('androidTestImplementation("net.zetetic', gradle)

    def test_wal_snapshot_must_include_committed_frames(self):
        # Demonstrate why copying only the main file is unsafe for a future migration.
        with tempfile.TemporaryDirectory() as tmp:
            original = Path(tmp)/'original.db'
            source = sqlite3.connect(original)
            try:
                source.execute('PRAGMA journal_mode=WAL')
                source.execute('PRAGMA wal_autocheckpoint=0')
                source.execute('CREATE TABLE sample(id INTEGER PRIMARY KEY, value TEXT)')
                source.commit()
                source.execute('PRAGMA wal_checkpoint(TRUNCATE)')
                source.execute("INSERT INTO sample VALUES(1,'committed-in-wal')")
                source.commit()
                self.assertGreater(Path(str(original)+'-wal').stat().st_size, 0)
                stale = Path(tmp)/'main_only.db'
                stale.write_bytes(original.read_bytes())
                with closing(sqlite3.connect(stale)) as db, db:
                    self.assertEqual(db.execute('SELECT COUNT(*) FROM sample').fetchone()[0], 0)
                destination = sqlite3.connect(':memory:')
                try:
                    source.backup(destination)
                    self.assertEqual(destination.execute('SELECT * FROM sample').fetchall(), [(1,'committed-in-wal')])
                    self.assertEqual(destination.execute('PRAGMA integrity_check').fetchone()[0], 'ok')
                finally:
                    destination.close()
            finally:
                source.close()

    def test_real_android_test_registered_and_disposable(self):
        text=(ROOT/'app/src/androidTest/java/com/altamam/app/FoundationInstrumentation.kt').read_text()
        self.assertIn('exerciseCorruptionPreservation()', text.split('private fun exerciseCorruptionPreservation',1)[0])
        block=text.split('private fun exerciseCorruptionPreservation()',1)[1].split('/** Disposable synthetic report.',1)[0]
        for item in ['altamam-corruption-test-${UUID.randomUUID()}', 'original.contentEquals(file.readBytes())', 'repeat(2)', 'finally { ctx.deleteDatabase(name) }']:
            self.assertIn(item,block)
