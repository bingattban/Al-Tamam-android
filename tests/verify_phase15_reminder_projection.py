import unittest
from pathlib import Path
P = Path(__file__).resolve().parents[1]/'app/src/main/java/com/altamam/app/data'
class ReminderProjection(unittest.TestCase):
    def test_read_session_rechecked(self):
        source=(P/'AlTamamRepository.kt').read_text()
        for method,call in [('listReminderNotes','readReminderNotes('),('nextReminderPopup','readNextReminderPopup(')]:
            body=source.split('override fun '+method+'()',1)[1].split('override fun ',1)[0]
            first=body.index('verifyTransactionActor(db, actor)')
            read=body.index(call)
            last=body.rindex('verifyTransactionActor(db, actor)')
            self.assertLess(first,read); self.assertLess(read,last)
            self.assertLess(last,body.index('db.setTransactionSuccessful()'))
            self.assertIn('finally { db.endTransaction() }',body)
    def test_popup_selection_has_no_sort_or_write(self):
        body=(P/'local/ReminderProjection.kt').read_text().split('internal fun readNextReminderPopup',1)[1]
        for forbidden in ['sorted','asReversed','mutableListOf','beginTransaction','setTransactionSuccessful','recordDelivery']:
            self.assertNotIn(forbidden,body)
        self.assertIn('ReminderStorageV8.scan(db, userId)',body)
        self.assertIn('createdAt <= previous',body)
if __name__=='__main__': unittest.main()
