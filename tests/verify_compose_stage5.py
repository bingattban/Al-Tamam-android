"""Source contracts for Compose migration; real Android build and UI tests are separate."""
import unittest
from pathlib import Path
ROOT=Path(__file__).resolve().parents[1]
P=ROOT/'app/src/main/java/com/altamam/app'
def source(path): return (P/path).read_text()
class ComposeStage5(unittest.TestCase):
    def test_user_actions_still_authorized_and_optimistic(self):
        s=source('ui/UsersActivity.kt')
        for token in ('repo.createUser(', 'repo.updateUser(target.id, name, chosen?.id, target)', 'repo.resetUserPassword(target.id, pass, confirmation, target)', 'repo.deleteUser(target.id, target)', 'current.sessionOwnerId to current.authVersion) != request.owner', 'ownerValid(request.owner)', 'MessageDialogs()', 'SecureFlagPolicy.SecureOn', 'PasswordVisualTransformation()', 'password = ""; confirm = ""'):
            self.assertIn(token,s)
        self.assertNotIn('rememberSaveable',s)
        self.assertNotIn('MaterialAlertDialogBuilder',s)
    def test_pdf_preview_real_rendering_scoped_and_owner_bound(self):
        s=source('ui/ReportsActivity.kt')
        for token in ('PdfRenderer(descriptor)', 'renderer.use(block)', 'renderer.openPage(index).use', 'page.render(bitmap', 'bitmap.asImageBitmap()', '2048.0 / maxOf', 'snapshot.userId', 'snapshot.authVersion', 'ownerValid(snapshot)', 'renderedPdf === pdf', 'pdfFile.delete()', 'closeRenderedPdf()', 'SecureFlagPolicy.SecureOn','launchPdfExport(pdf.snapshot)'):
            self.assertIn(token,s)
        self.assertNotIn('MaterialAlertDialogBuilder',s)
        self.assertNotIn('ImageView(',s)
    def test_date_picker_utc_and_all_call_sites_migrated(self):
        s=source('ui/compose/TamamDateButton.kt')
        for token in ('rememberDatePickerState', 'DatePickerDialog(', 'DateUtils.today()', 'atStartOfDay(ZoneOffset.UTC)', 'atZone(ZoneOffset.UTC).toLocalDate()', 'SecureFlagPolicy.SecureOn'):
            self.assertIn(token,s)
        for name,count in {'PersonnelActivity':1,'CorrectionActivity':2,'CalendarAnalyticsActivity':4,'ReportsActivity':4,'QuickAttendanceDialog':4,'DailyAttendanceActivity':2,'EmployeeProfileDialog':2}.items():
            self.assertEqual(source('ui/'+name+'.kt').count('TamamDateButton('),count)
    def test_no_legacy_dialog_or_unused_widget_factories(self):
        allsrc='\n'.join(p.read_text() for p in P.rglob('*.kt'))
        for token in ('MaterialAlertDialogBuilder','android.app.DatePickerDialog','fun createStatusBadge','fun createCard','fun createTableCell','fun createSectionTitle','UiHelper.showDatePicker'):
            self.assertNotIn(token,allsrc)
        self.assertNotIn('implementation(libs.androidx.constraintlayout)',(ROOT/'app/build.gradle.kts').read_text())
        self.assertIn('Snackbar.make',source('util/UiHelper.kt'))
if __name__=='__main__': unittest.main()
