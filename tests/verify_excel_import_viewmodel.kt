import com.altamam.app.model.*
import com.altamam.app.ui.state.*
fun main() {
    val user = UserAccount("root", "root", "root@example.invalid", "root", UserRole.SUPER_ADMIN, null, true, true, "", "", 1L)
    val owner = user.id to user.authVersion
    val valid = ImportRowCandidate(2, "101", "rank", "a b c d", "shift", "s", false, false, false, null)
    val rejected = valid.copy(excelRowNumber = 3, rejectionReason = "duplicate")
    val unknown = valid.copy(excelRowNumber = 4, employeeCode = "102", isUnknownShift = true, duplicateNameWarning = true)
    val preview = ImportPreviewResult(3, listOf(valid, unknown), listOf(rejected), listOf(unknown), listOf(unknown), user.id, user.authVersion)
    val vm = ExcelImportViewModel()
    var count = 0
    fun test(name: String, block: () -> Unit) { block(); count++; println("PASS $name") }
    fun fresh() { vm.openView(user) }
    fun read(): ImportReadRequest { check(vm.beginPicker(owner)); return vm.beginRead(owner)!! }
    fun loaded(p: ImportPreviewResult = preview) { fresh(); check(vm.finishRead(read(), Result.success(p))) }
    test("active owner required") { check(!vm.beginPicker(owner)); vm.openView(user.copy(isActive = false)); check(!vm.beginPicker(owner)); fresh(); check(!vm.beginPicker("other" to 1L)); check(!vm.beginPicker(user.id to 2L)); check(!vm.beginPicker(null)); check(vm.beginPicker(owner)) }
    test("picker locks repeated launches") { check(!vm.beginPicker(owner)); check(vm.state.value.busy); check(vm.beginConfirmation(owner) == null); vm.cancelPicker(); check(!vm.state.value.busy) }
    test("picker cancel retains existing preview") { loaded(); check(vm.beginPicker(owner)); vm.cancelPicker(); check(vm.state.value.preview == preview); check(!vm.state.value.busy) }
    test("read requires an active picker") { fresh(); check(vm.beginRead(owner) == null); check(vm.beginPicker(owner)); check(vm.beginRead("wrong" to 1L) == null); check(vm.beginRead(owner) != null); check(vm.beginRead(owner) == null) }
    test("read locks selection and confirmation") { check(!vm.beginPicker(owner)); check(vm.beginConfirmation(owner) == null); vm.cancelPicker(); check(vm.state.value.phase == ImportPhase.READING) }
    test("read retains all preview diagnostics") { loaded(); check(vm.state.value.preview == preview); check(vm.state.value.preview !== preview); check(!vm.state.value.busy) }
    test("preview collection snapshot isolates loader changes") { val rows = mutableListOf(valid); loaded(preview.copy(validNewRows = rows)); rows.clear(); check(vm.state.value.preview!!.validNewRows == listOf(valid)) }
    test("new file clears old preview and failure allows retry") { loaded(); val t = read(); check(vm.state.value.preview == null); check(vm.finishRead(t, Result.failure(Exception()))); check(vm.state.value.preview == null && !vm.state.value.busy); check(vm.beginPicker(owner)) }
    test("stale or wrong owner preview discarded") { fresh(); val old = read(); fresh(); val new = read(); check(!vm.finishRead(old, Result.success(preview))); check(vm.finishRead(new, Result.success(preview.copy(previewAuthVersion = 2)))); check(vm.state.value.preview == null); check(!vm.state.value.busy) }
    test("empty valid rows cannot commit") { loaded(preview.copy(validNewRows = emptyList())); check(vm.beginConfirmation(owner) == null) }
    test("confirmation captures preview and locks picker") { loaded(); val t = vm.beginConfirmation(owner)!!; check(t.preview === vm.state.value.preview); check(!vm.beginPicker(owner)); check(vm.beginConfirmation(owner) == null); check(vm.beginRead(owner) == null); check(!vm.beginCommit(t, "wrong" to 1L)); vm.cancelConfirmation(t); check(!vm.state.value.busy) }
    test("cancelled or forged confirmation cannot commit") { loaded(); val t = vm.beginConfirmation(owner)!!; check(!vm.beginCommit(ImportConfirmation(t.preview, owner), owner)); vm.cancelConfirmation(t); check(!vm.beginCommit(t, owner)); val new = vm.beginConfirmation(owner)!!; vm.cancelConfirmation(t); check(vm.state.value.phase == ImportPhase.CONFIRMING); check(vm.beginCommit(new, owner)) }
    test("commit is single use and successful completion clears preview") { loaded(); val t = vm.beginConfirmation(owner)!!; check(vm.beginCommit(t, owner)); check(!vm.beginCommit(t, owner)); vm.cancelConfirmation(t); check(vm.state.value.phase == ImportPhase.COMMITTING); check(vm.finishCommit(t, true)); check(!vm.finishCommit(t, true)); check(vm.state.value.preview == null && !vm.state.value.busy) }
    test("failed commit retains diagnostics for explicit retry") { loaded(); val t = vm.beginConfirmation(owner)!!; check(vm.beginCommit(t, owner)); check(vm.finishCommit(t, false)); check(vm.state.value.preview == preview); check(vm.beginConfirmation(owner) != null) }
    test("session switch invalidates commit and read completions") { loaded(); val t = vm.beginConfirmation(owner)!!; check(vm.beginCommit(t, owner)); vm.openView(user.copy(authVersion = 2L)); check(!vm.finishCommit(t, true)); check(!vm.beginPicker(owner)); check(vm.state.value.preview == null); fresh(); val r = read(); vm.clearView(); check(!vm.finishRead(r, Result.success(preview))); check(!vm.beginPicker(owner)) }
    test("same account relogin rejects previous preview") {
        val first = user.copy(sessionId="first"); val second = user.copy(sessionId="second")
        val key = second.sessionOwnerId to second.authVersion
        vm.openView(second); check(vm.beginPicker(key)); val req=vm.beginRead(key)!!
        check(vm.finishRead(req, Result.success(preview.copy(previewSessionId=first.sessionId))))
        check(vm.state.value.preview==null && vm.beginConfirmation(key)==null)
    }
    println("$count Excel import ViewModel scenarios passed")
}
