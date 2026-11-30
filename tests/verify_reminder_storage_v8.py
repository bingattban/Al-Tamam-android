"""Exercise the actual V8 SQLite DDL and verify transactional integration (host SQLite)."""
import re, sqlite3, unittest, uuid
from pathlib import Path
P=Path(__file__).resolve().parents[1]/'app/src/main/java/com/altamam/app/data'
S=(P/'local/ReminderStorageV8.kt').read_text()
DDL=re.findall(r'db.execSQL\("""(.*?)"""\.trimIndent\(\)\)',S,re.S)
Q=re.search(r'private const val SELECT_FOR_USER = "(.*?)"',S)[1]
class ReminderStorage(unittest.TestCase):
    def setUp(self):
        self.db=sqlite3.connect(':memory:'); self.addCleanup(self.db.close)
        self.db.execute('PRAGMA foreign_keys=ON')
        for sql in DDL: self.db.execute(sql)
        self.id='reminder_note_'+str(uuid.uuid4())
        self.row=(self.id,'عنوان','محتوى','مدير','2026-11-28','2026-11-28','09:30',3,45,0,0,0)
        self.db.execute('INSERT INTO reminder_notes VALUES (?,?,?,?,?,?,?,?,?,?,?,?)',self.row)
    def test_isolated_delivery(self):
        self.db.execute('INSERT INTO reminder_deliveries VALUES (?,?,?,?)',(self.id,'a',2,12345))
        self.assertEqual(self.db.execute(Q+' WHERE n.id=?',('a',self.id)).fetchone()[-2:],(2,12345))
        self.assertEqual(self.db.execute(Q+' WHERE n.id=?',('b',self.id)).fetchone()[-2:],(None,None))
        self.db.execute('INSERT OR REPLACE INTO reminder_deliveries VALUES (?,?,?,?)',(self.id,'a',3,23456))
        self.assertEqual(self.db.execute('SELECT count(*) FROM reminder_deliveries').fetchone()[0],1)
    def test_constraints(self):
        for count, next_at in [(0,1),(4,1),(1,-1),(1.5,1)]:
            with self.assertRaises(sqlite3.IntegrityError): self.db.execute('INSERT INTO reminder_deliveries VALUES (?,?,?,?)',(self.id,'a',count,next_at))
        with self.assertRaises(sqlite3.IntegrityError): self.db.execute('INSERT INTO reminder_deliveries VALUES (?,?,?,?)',('absent','a',1,0))
        self.db.execute('INSERT INTO reminder_deliveries VALUES (?,?,?,?)',(self.id,'a',1,0))
        with self.assertRaises(sqlite3.IntegrityError): self.db.execute('UPDATE reminder_deliveries SET shown_count=4')
        for update in ['deleted=1','interval_minutes=10',"reminder_time='24:00'",'repeat_count=0']:
            with self.assertRaises(sqlite3.IntegrityError): self.db.execute('UPDATE reminder_notes SET '+update)
    def test_soft_delete_and_historical_user(self):
        self.db.execute('INSERT INTO reminder_deliveries VALUES (?,?,?,?)',(self.id,'deleted-account',1,0))
        self.db.execute('UPDATE reminder_notes SET stopped=1, deleted=1')
        self.assertEqual(self.db.execute(Q+' WHERE n.deleted=0',('deleted-account',)).fetchall(),[])
        self.assertEqual(self.db.execute('SELECT count(*) FROM reminder_deliveries').fetchone()[0],1)
        self.assertEqual(self.db.execute('PRAGMA foreign_key_check').fetchall(),[])
    def test_transaction_rolls_back(self):
        self.db.commit()
        with self.assertRaises(sqlite3.IntegrityError):
            with self.db:
                self.db.execute('UPDATE reminder_notes SET stopped=1')
                self.db.execute('INSERT INTO reminder_deliveries VALUES (?,?,?,?)',(self.id,'a',4,0))
        self.assertEqual(self.db.execute('SELECT stopped FROM reminder_notes').fetchone(),(0,))
    def test_parent_repeat_limit_cannot_drop_below_any_delivery(self):
        self.db.executemany('INSERT INTO reminder_deliveries VALUES (?,?,?,?)', [(self.id,'a',1,0),(self.id,'deleted-account',3,0)])
        with self.assertRaises(sqlite3.IntegrityError):
            self.db.execute('UPDATE reminder_notes SET repeat_count=2 WHERE id=?',(self.id,))
        self.assertEqual(self.db.execute('SELECT repeat_count FROM reminder_notes').fetchone(),(3,))
        self.db.execute('UPDATE reminder_notes SET repeat_count=4 WHERE id=?',(self.id,))
        self.assertEqual(self.db.execute('SELECT repeat_count FROM reminder_notes').fetchone(),(4,))
    def test_existing_v8_can_install_guard_idempotently(self):
        self.db.execute('DROP TRIGGER reminder_note_repeat_limit_update')
        guard=next(sql for sql in DDL if 'reminder_note_repeat_limit_update' in sql)
        self.db.execute(guard); self.db.execute(guard)
        self.db.execute('INSERT INTO reminder_deliveries VALUES (?,?,?,?)',(self.id,'a',2,0))
        with self.assertRaises(sqlite3.IntegrityError): self.db.execute('UPDATE reminder_notes SET repeat_count=1')
        self.assertIn('ReminderStorageV8.installDeliveryLimitGuard(db)',(P/'local/AlTamamDbHelper.kt').read_text().split('override fun onCreate',1)[0])
    def validation_sql(self):
        return "SELECT 1 FROM reminder_deliveries" + S.split('db.rawQuery("""SELECT 1 FROM reminder_deliveries',1)[1].split('""".trimIndent()',1)[0]
    def test_validation_detects_old_inconsistent_delivery_for_any_user(self):
        sql=self.validation_sql()
        self.db.execute('INSERT INTO reminder_deliveries VALUES (?,?,?,?)',(self.id,'deleted-account',3,0))
        self.assertEqual(self.db.execute(sql).fetchall(),[])
        self.db.execute('DROP TRIGGER reminder_note_repeat_limit_update')
        self.db.execute('UPDATE reminder_notes SET repeat_count=1')
        self.assertEqual(self.db.execute(sql).fetchall(),[(1,)])
    def test_validation_detects_orphan_delivery(self):
        sql=self.validation_sql()
        self.db.commit(); self.db.execute('PRAGMA foreign_keys=OFF')
        self.db.execute('INSERT INTO reminder_deliveries VALUES (?,?,?,?)',('missing','old-user',1,0))
        self.assertEqual(self.db.execute(sql).fetchall(),[(1,)])
    def test_legacy_validation_precedes_removal(self):
        migration=S.split('fun migrateLegacy',1)[1].split('private fun value',1)[0]
        self.assertLess(migration.index('validateStored(db)'),migration.index('db.delete("system_meta"'))
    def test_upgrade_and_restore_wiring(self):
        h=(P/'local/AlTamamDbHelper.kt').read_text(); r=(P/'AlTamamRepository.kt').read_text(); b=(P/'local/BackupPayloadQueries.kt').read_text()
        self.assertIn('if (oldVersion < 8)',h)
        self.assertIn('ReminderStorageV8.migrateLegacy(db)',h)
        migration=S.split('fun migrateLegacy',1)[1].split('private fun value',1)[0]
        self.assertLess(migration.index('insert(db'),migration.index('db.delete("system_meta"'))
        self.assertIn('if (schemaVersion < 8) ReminderStorageV8.migrateLegacy(db)',r)
        self.assertIn('ReminderStorageV8.validateStored(db)',r)
        self.assertIn('for (table in V8_BACKUP_TABLES) payload.put(table, captureBackupTable(db, table))',b)
        self.assertIn('schemaVersion < 8 && table in V8_BACKUP_TABLES',b)
        self.assertIn('note.reminderShownCount != expectedCount',r)
        self.assertIn('!value.has("repeat_count") && id in legacyReadIds', (P/'local/ReminderProjection.kt').read_text())
if __name__=='__main__': unittest.main()
