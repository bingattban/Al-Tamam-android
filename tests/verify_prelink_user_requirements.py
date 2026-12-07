import sqlite3, unittest, re
from pathlib import Path
ROOT=Path(__file__).resolve().parents[1]
P=ROOT/'app/src/main/java/com/altamam/app'
class UserRequirements(unittest.TestCase):
    def setUp(self):
        self.db=sqlite3.connect(':memory:')
        self.db.executescript('''create table effective_grant_members(grant_id text, employee_id text, period_start text, period_end text);
        create table leave_permission_grants(id text, grant_type text, is_frozen int,start_date text,end_date text);
        insert into leave_permission_grants values('leave','leave',1,'2026-11-25','2026-11-28'),('permission','permission',1,'2026-11-25','2026-11-28'),('draft','leave',0,'2026-11-25','2026-11-28');
        insert into effective_grant_members values('leave','one','2026-11-20',null),('leave','two','2026-11-20','2026-11-26'),('permission','three','2026-11-20',null),('draft','four','2026-11-20',null);''')
        self.query=re.search(r'"""(SELECT 1 FROM effective_grant_members.*?)"""',(P/'data/local/AccountReadQueries.kt').read_text(),re.S)[1]
    def tearDown(self): self.db.close()
    def on_leave(self,id,date): return self.db.execute(self.query,(id,date,date,date,date)).fetchone() is not None
    def test_inclusive_leave_dates(self):
        for day,expected in [('2026-11-24',False),('2026-11-25',True),('2026-11-28',True),('2026-11-29',False)]: self.assertEqual(self.on_leave('one',day),expected)
    def test_frozen_membership_not_permission_or_draft(self):
        self.assertTrue(self.on_leave('two','2026-11-26'))
        for employee in ['two','three','four','unknown']: self.assertFalse(self.on_leave(employee,'2026-11-27'))
    def test_local_access_guard(self):
        r=(P/'data/AlTamamRepository.kt').read_text(); a=(P/'data/local/AccountReadQueries.kt').read_text()
        self.assertIn('isSupervisorOnLeave(writableDb',r);self.assertIn('isSupervisorOnLeave(db, empId',r);self.assertIn('isSupervisorOnLeave(db, actor.linkedEmployeeId',a)
        self.assertIn('user.role != UserRole.SUPER_ADMIN && isSupervisorOnLeave(writableDb',r)
        self.assertIn('if (user.role != UserRole.SUPER_ADMIN) {',r)
        self.assertIn('actor.role != com.altamam.app.model.UserRole.SUPER_ADMIN',a)
        self.assertIn('لا يحق للمشرف تعديل إجازة معتمدة',r);self.assertIn('لا يحق للمشرف تعديل إجازة معتمدة',(P/'data/local/AttendanceCorrectionPlanner.kt').read_text())
    def test_note_role_storage_and_alert(self):
        r=(P/'data/AlTamamRepository.kt').read_text(); add=r.split('override fun addReminderNote',1)[1].split('override fun listReminderNotes',1)[0]
        for item in ['requireRole(UserRole.SUPER_ADMIN, UserRole.ADMIN)','authenticatedWrite(db, actor)','insertAuditLog','ReminderStorageV8.insert(db, id, value)']: self.assertIn(item,add)
        self.assertNotIn('list.addAll(readReminderNotes',r)
        self.assertIn('override fun nextReminderPopup()',r)
        self.assertIn('if (alert.isReminderNote) return canPresentReminder',(P/'util/AlertPresentationPolicy.kt').read_text())
        self.assertIn('ReminderNotesActivity::class.java, adminOnly = true',(P/'ui/ManagementFragment.kt').read_text())
    def test_scheduled_note_storage_and_filter(self):
        r=(P/'data/AlTamamRepository.kt').read_text()
        self.assertIn('DateUtils.parseDate(reminderDate).isBefore(DateUtils.today())',r)
        self.assertIn('put("reminder_date", reminderDate)',r)
        projection=(P/'data/local/ReminderProjection.kt').read_text()
        self.assertIn('AlertPresentationPolicy.canPresentReminder(note, now)',projection)
        self.assertIn('readReminderNotes(db, actor.id, sessionManager.getReadNotificationIds(actor))',r)
        self.assertIn('readNextReminderPopup(db, actor.id, sessionManager.getReadNotificationIds(actor), now)',r)
        self.assertIn('if (value.has("reminder_date"))',projection)
        self.assertIn('note.has("reminder_date") && !DateUtils.isValidIsoDate', (P/'data/local/ReminderStorageV8.kt').read_text())
    def test_scheduled_note_ui_and_delivery(self):
        ui=(P/'ui/ReminderNotesActivity.kt').read_text(); vm=(P/'ui/state/NotificationsViewModel.kt').read_text()
        self.assertIn('TamamDateButton(reminderDate',ui)
        self.assertIn('repo.addReminderNote(t, m, d, time, n, interval)',ui)
        self.assertIn('!busy && validDate',ui)
        self.assertIn('notifications.filter { !it.isReminderNote }',vm)
    def test_scheduled_note_server_guards(self):
        s=(ROOT/'server/schema_reminder_notes.sql').read_text()
        self.assertIn('reminder_date date not null',s)
        self.assertIn('existing.reminder_date is distinct from p_reminder_date',s)
        self.assertIn('p_reminder_date < (pg_catalog.statement_timestamp()',s)
        self.assertIn("note.reminder_date + note.reminder_time > (n at time zone 'Asia/Aden')",s)
        self.assertIn("m.role in ('admin','super_admin')",s)
        self.assertIn('at_access.active_membership(organization_id) and not deleted and (',s)
    def test_popup_persistence_and_controls(self):
        r=(P/'data/AlTamamRepository.kt').read_text(); ui=(P/'ui/ReminderNotesActivity.kt').read_text(); base=(P/'ui/BaseAuthActivity.kt').read_text()
        for item in ['reminder_time','repeat_count','deliveries','expectedCount + 1','note.reminderShownCount != expectedCount','nextReminderAt(now, note.reminderIntervalMinutes)','ReminderStorageV8.stop(db, id, delete)']:
            self.assertIn(item,r)
        self.assertIn('requireRole(UserRole.SUPER_ADMIN, UserRole.ADMIN)',r.split('override fun changeReminderNoteState',1)[1].split('override fun listReminderNotes',1)[0])
        for item in ['TimePickerDialog','repo.changeReminderNoteState(note.id, delete)','إيقاف التنبيه','حذف الملاحظة']:
            self.assertIn(item,ui)
        for item in ['.setTitle(note.title).setMessage(note.message)','repo.acknowledgeReminderPopup(note.id, note.reminderShownCount)','UiHelper.playNotificationSound(this)','generation != reminderGeneration','stopReminderPopups()']:
            self.assertIn(item,base)
    def test_popup_server_state_and_receipts(self):
        s=(ROOT/'server/schema_reminder_notes.sql').read_text()
        for item in ['repeat_count between 1 and 100','shown_count between 1 and 100','not deleted or stopped','old.deleted and not new.deleted','p_expected=actual','n+pg_catalog.make_interval(mins => note.interval_minutes)','note.deleted or note.stopped','dispatch_reminder_state','revoke all on function at_private.dispatch_reminder_state']:
            self.assertIn(item,s)
    def test_popup_interval_options_and_backward_compatibility(self):
        r=(P/'data/AlTamamRepository.kt').read_text(); ui=(P/'ui/ReminderNotesActivity.kt').read_text(); policy=(P/'util/AlertPresentationPolicy.kt').read_text(); backup=(P/'data/local/BackupPayloadQueries.kt').read_text(); s=(ROOT/'server/schema_reminder_notes.sql').read_text()
        self.assertIn('listOf(5, 15, 30, 45, 60)',policy)
        self.assertIn('TamamSelect("الفاصل بين مرات الظهور", AlertPresentationPolicy.REMINDER_INTERVAL_OPTIONS',ui)
        self.assertIn('put("interval_minutes", intervalMinutes)',r)
        for source in [(P/'data/local/ReminderProjection.kt').read_text(),(P/'data/local/ReminderStorageV8.kt').read_text()]:
            self.assertIn('optInt("interval_minutes", -1) else 5',source)
            self.assertIn('validReminderInterval(interval)',source)
        self.assertIn('existing.interval_minutes is distinct from p_interval_minutes',s)
        self.assertIn('interval_minutes in (5,15,30,45,60)',s)
    def test_ocr_only_previews(self):
        d=(P/'ui/QuickAttendanceDialog.kt').read_text(); o=(P/'util/AttendanceImageOcr.kt').read_text(); activity=(P/'ui/DailyAttendanceActivity.kt').read_text()
        self.assertIn('model.editText(it)',d);self.assertIn('dateReviewed(p)',d);self.assertIn('reviewedImageDate == p.date',d);self.assertIn('repo.commitQuickAttendance(p)',d)
        self.assertIn('ActivityResultContracts.TakePicture()',activity);self.assertIn('ActivityResultContracts.GetContent()',activity);self.assertIn('runAuthorizedTask',activity)
        self.assertIn('tess.init(dataDir.absolutePath, "ara+eng")',o);self.assertNotIn('http',o);self.assertIn('bitmap.recycle()',o)
        for lang in ['ara','eng']: self.assertGreater((ROOT/f'app/src/main/assets/ocr/tessdata/{lang}.traineddata').stat().st_size,100000)
        self.assertNotIn('android.permission.INTERNET',(ROOT/'app/src/main/AndroidManifest.xml').read_text())
    def test_server_leave_gate_and_note_rbac(self):
        access=(ROOT/'server/schema_access_gate.sql').read_text(); sync=(ROOT/'server/schema_sync.sql').read_text(); notes=(ROOT/'server/schema_reminder_notes.sql').read_text()
        self.assertIn('block_supervisor_leave_token',access);self.assertIn('supabase_auth_admin',access);self.assertIn('supervisor on approved leave',access);self.assertIn('gm.employee_id=actor_employee',sync)
        self.assertIn("actor_role not in ('admin','super_admin')",notes);self.assertIn('user_id=(select auth.uid())',notes);self.assertIn('revoke all on function at_private.dispatch_reminder_note',notes)
if __name__=='__main__': unittest.main()
