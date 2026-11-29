#!/usr/bin/env python3
"""D01–D04i source-contract tests; NOT Android on-device/instrumentation tests."""
from pathlib import Path
import re
import unittest

ROOT = Path(__file__).resolve().parents[1]
BASE = ROOT / 'app/src/main/java/com/altamam/app'
def read(path): return (BASE / path).read_text(encoding='utf-8')
R = read('data/AlTamamRepository.kt')
M = read('model/Models.kt')
H = read('ui/HomeFragment.kt')
MON = read('ui/MonthlyRosterFragment.kt')
MON_VM = read('ui/state/MonthlyRosterViewModel.kt')
DAILY = read('ui/DailyAttendanceActivity.kt')
PERSONNEL = read('ui/PersonnelActivity.kt')
CORR = read('ui/CorrectionActivity.kt')
IMPORT = read('ui/ExcelImportActivity.kt')
EXCEL = read('util/ExcelHelper.kt')
REPORT = read('ui/ReportsActivity.kt')
PDF = read('util/PdfReportExporter.kt')
MANAGEMENT = read('ui/ManagementFragment.kt')
SHIFTS = read('ui/StatusesShiftsActivity.kt')
USERS = read('ui/UsersActivity.kt')
AUDIT = read('ui/AuditLogActivity.kt')
MANIFEST = (ROOT / 'app/src/main/AndroidManifest.xml').read_text()

class DContracts(unittest.TestCase):
    def test_d01_login_route_only_exported_activity(self):
        activities = re.findall(r'<activity\b[^>]*android:name="([^"]+)"[^>]*android:exported="([^"]+)"', MANIFEST)
        self.assertIn(('.ui.LoginActivity','true'), activities)
        self.assertTrue(all(x == 'false' for a,x in activities if a != '.ui.LoginActivity'))
    def test_d02_no_fake_attendance_for_missing_employee(self):
        self.assertIn('val rows = readHomeRows(db, dateStr, statuses)', R)
        home_queries = read('data/local/HomeReadQueries.kt')
        self.assertIn('records[employee.id] ?: (null to null)', home_queries)
        self.assertIn('HomeEmployeeRow(employee, record?.let { statuses[it.statusId] }, record, streak)', home_queries)
        self.assertIn('val id = row.status?.id ?: continue', R)
        self.assertIn('countsByStatus[id] = (countsByStatus[id] ?: 0) + 1', R)
        self.assertNotIn('key = "integrity_gap"', R)
        self.assertIn('تنبيه سلامة البيانات', H)
        self.assertIn('غير محددة — سجل ناقص', H)
    def test_d02_total_and_status_tables_read_only(self):
        self.assertIn('if (card.key == "total") allRows', read('ui/state/HomeViewModel.kt'))
        self.assertIn('row.contextualStatusName', H)
        self.assertIn('showEmployeeProfileDialog', H)
        self.assertNotIn('approveDailyStatus(', H)
    def test_d03_month_historical_and_state(self):
        self.assertIn('history.snapshot(emp, identityDate', R)
        self.assertIn('readEmployeeAttendanceRange(db, employeeId, startDate, endDate)', R)
        self.assertIn('resolveHistoricalAttendance(db, statuses, records)', read('data/local/ReportingReadQueries.kt'))
        self.assertIn('missingEligibleDays', MON)
        self.assertIn('حسب الشفت الفعلي لكل يوم', MON_VM)
        self.assertIn('shiftProjection.includedDays', R)
        self.assertIn('val identityDate = if (shiftIdFilter != null)', R)
        self.assertIn('minOf(snapshotDate', R)
        self.assertIn('outsideSelectedShiftDays', MON)
    def test_d03_export_with_dynamic_custom_palette(self):
        self.assertIn('val customPalette', EXCEL)
        self.assertIn('buildStatusStyles(customPalette)', EXCEL)
        self.assertIn('customStyleIndices[', EXCEL)
        self.assertIn('MonthlyExportSnapshot(selectedMonth, data.filters.selectedShiftId, data.filters.searchQuery, shiftLabel', MON_VM)
        self.assertIn('snapshot.month, allRows, snapshot.shiftLabel', MON)
    def test_d04a_group_confirmed_membership(self):
        self.assertIn('expectedGroupEmployeeIds', R)
        self.assertIn('latestIds != previewIds', R)
        self.assertIn('val sealedCount', R)
        self.assertIn('executeApprove(request, preview.signature)', DAILY)
        self.assertIn('repo.previewDailyApproval(', DAILY)
        self.assertIn('showMessage("معاينة نهائية قبل الاعتماد', DAILY)
    def test_d04b_employee_creation_and_removal(self):
        self.assertIn('if (!isFourPartName(name))', R)
        self.assertIn('employee_code_registry', R)
        self.assertIn('تأكيد إزالة ${toRemove.size}', PERSONNEL)
        self.assertIn('repo.removeEmployeesFromForce', PERSONNEL)
        self.assertIn('negative = "إلغاء"', PERSONNEL)
    def test_d04c_correction_no_history_outside_membership(self):
        prepared = (BASE/'data/local/AttendanceCorrectionPlanner.kt').read_text().split('internal fun preparedCorrection(', 1)[1].split('internal fun correctionImpactPlan(', 1)[0]
        self.assertIn('membershipPeriods(db, emp.id).none { it.contains(startDateStr) && it.contains(endDateStr) }', prepared)
        self.assertIn('throw DomainException', prepared)
        apply = R.split('fun applyPastCorrection(', 1)[1].split('fun listActiveEmployees(', 1)[0]
        self.assertLess(apply.index('beginAuditedTransaction(db)'), apply.index('preparedCorrection('))
        self.assertIn('employeeId = request.employeeId', CORR)
        self.assertIn('CorrectionRequest(employee.id, status.id', read('ui/state/CorrectionViewModel.kt'))
        self.assertIn('getEmployeeAttendanceInRange', CORR)
    def test_d04de_dedicated_navigation_with_stable_status_shift_repositories(self):
        self.assertIn('focusSection = "statuses"', MANAGEMENT)
        self.assertIn('focusSection = "shifts"', MANAGEMENT)
        self.assertIn('focus_section', SHIFTS)
        self.assertIn('listStatuses(includeArchived = true)', SHIFTS)
        self.assertIn('repo.listShifts(', SHIFTS)
    def test_d04f_verify_headers_and_zip_guard(self):
        self.assertIn('listOf("الرقم", "الرقم (ع)", "الرتبة", "الاسم", "الشفت")', EXCEL)
        self.assertIn('readBoundedZipEntry', EXCEL)
        self.assertIn('لم يتم استيراد أي صف', R)
        planner=(BASE/'util/EmployeeImportPlanner.kt').read_text()
        self.assertIn('seenNamesInFile', planner)
        self.assertIn('nonQuad ->', planner)
        self.assertNotIn('missingFields.add("الرقم")', planner)
    def test_d04f_import_runs_off_main_thread_and_confirmed(self):
        self.assertGreaterEqual(IMPORT.count('runAuthorizedTask(task = {'), 2)
        base = read('ui/BaseAuthActivity.kt')
        self.assertIn('worker.submit(action)', base)
        queue=read('util/LifecycleTaskQueue.kt')
        self.assertIn('worker.execute(entry)', queue)
        self.assertIn('runOnUiThread {', base)
        self.assertIn('model.beginCommit(request, currentOwner())', IMPORT)
        self.assertIn('onResult = { result ->', IMPORT)
        self.assertIn('أوافق على استيراد الصالح فقط', IMPORT)
        self.assertIn('ImportRowCandidate', (BASE/'util/EmployeeImportPlanner.kt').read_text())
    def test_d04g_historical_employee_data_reported_in_preview_and_pdf(self):
        report_queries = Path(__file__).resolve().parents[1]/'app/src/main/java/com/altamam/app/data/local/ReportingReadQueries.kt'
        self.assertIn('identitySpans.add(HistoricalIdentitySpan', report_queries.read_text())
        self.assertIn('historicalIdentityPeriods = identitySpans', report_queries.read_text())
        self.assertIn('rep.historicalIdentityPeriods', REPORT)
        self.assertIn('rep.historicalIdentityPeriods', PDF)
        self.assertIn('listEmployeesForReporting(', R)
    def test_d04g_real_pdf_preview_and_private_file_cleanup(self):
        self.assertIn('PdfRenderer(', REPORT)
        self.assertIn('File.createTempFile(', REPORT)
        self.assertIn('pdfFile.delete()', REPORT)
        self.assertIn('Text("معاينة صفحات PDF")', REPORT)
        self.assertIn('groupLeaveDaysCount', PDF)
        self.assertNotIn(' | سجلات ناقصة: ${rep.missingEligibleDays} | سجلات ناقصة:', PDF)
    def test_d04h_user_restrictions(self):
        self.assertIn('UserRole.SUPER_ADMIN, UserRole.ADMIN', R)
        self.assertIn('screenAccessError', USERS)
        self.assertIn('item.adminOnly && current.role', MANAGEMENT)
    def test_d04i_audit_log_role_protected_table(self):
        self.assertIn('repo.listAuditLogs', AUDIT)
        for heading in ('"اسم العملية"', '"منفذ العملية"', '"المنفذ عليه"', '"التفاصيل قبل"', '"التفاصيل بعد"'):
            self.assertIn(heading, AUDIT)
        self.assertIn('override fun deleteAuditLog', R)
        self.assertIn('requireRole(UserRole.SUPER_ADMIN)', R.split('override fun deleteAuditLog',1)[1].split('private fun auditDeletionKey',1)[0])
    def test_export_only_announces_success_after_nonnull_file_stream(self):
        self.assertIn('?: throw DomainException("تعذر فتح ملف Excel', MON)
        self.assertIn('?: throw DomainException("تعذر فتح ملف PDF', REPORT)
    def test_no_supabase_execution_from_ui(self):
        for source in (DAILY, PERSONNEL, CORR, IMPORT, REPORT, H, MON):
            self.assertNotIn('SupabaseClient(', source)
            self.assertNotIn('supabase.co', source)

if __name__ == '__main__':
    unittest.main(verbosity=2)
