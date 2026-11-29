import com.altamam.app.model.SmartNotification
import com.altamam.app.ui.state.NotificationsViewModel
import java.time.Instant
import java.time.LocalDate

fun main() {
    var count = 0
    fun ok(value: Boolean, label: String) { check(value) { label }; count++ }
    val owner = "admin" to 1L
    val other = "admin" to 2L
    val date = LocalDate.parse("2026-11-25")
    val now = Instant.parse("2026-11-25T20:45:00Z")
    val a = SmartNotification("leave", "title", "message", "warning", "emp", expirationDate = date.toString())
    val b = a.copy(id="pending", expirationDate=null)
    val read = a.copy(isRead=true)
    val m = NotificationsViewModel()
    ok(m.beginRefresh(date)==null && !m.requestDialog(owner), "no anonymous loads")
    m.resume(owner)
    val r = m.beginRefresh(date)!!
    ok(m.requestDialog(owner) && m.state.value.dialogLoading && m.beginRefresh(date)==null, "coalesce dialog and counter")
    ok(!m.requestDialog(owner), "reject duplicate open")
    val delivery = m.finish(r,owner,Result.success(listOf(a,b)),30,now)!!
    ok(delivery.dueCount==1 && m.state.value.unread==2 && m.state.value.label=="التنبيهات (2)", "reminder and badge")
    val dialog = m.state.value.dialog!!
    ok(m.canRead(dialog,owner,date) && !m.canRead(dialog,other,date) && !m.canRead(dialog.toMutableList(),owner,date), "bound snapshot")
    val pending = m.beginRefresh(date)!!
    m.afterMarkRead()
    val updated = m.beginRefresh(date)!!
    ok(m.finish(pending,owner,Result.success(listOf(a,b)),30,now)==null, "pre-mark result invalidated")
    ok(m.finish(updated,owner,Result.success(listOf(read,b)),30,now)!!.dueCount==0 && m.state.value.unread==1, "updated badge")
    val failure = m.beginRefresh(date)!!
    m.requestDialog(owner)
    val error = m.finish(failure,owner,Result.failure(IllegalStateException()),30,now)!!
    ok(error.dialogFailed && error.delayMillis==60000L && m.state.value.unread==1 && m.state.value.readFailed && m.state.value.label=="التنبيهات (!)" && !m.state.value.dialogLoading, "failure retains count")
    val cancel = m.beginRefresh(date)!!
    m.requestDialog(owner); m.closeDialog()
    m.finish(cancel,owner,Result.success(listOf(a,b)),30,now)
    ok(m.state.value.dialog==null && !m.state.value.dialogLoading && !m.state.value.readFailed, "tab change cancels dialog only")
    val paused = m.beginRefresh(date)!!
    m.pause()
    ok(m.state.value.dialog==null && m.state.value.unread==0 && m.finish(paused,owner,Result.success(listOf(a)),30,now)==null, "pause invalidates")
    m.resume(owner)
    ok(m.finish(m.beginRefresh(date)!!,owner,Result.success(listOf(a)),30,now)!!.dueCount==0, "same session no repeat reminder")
    val stale = m.beginRefresh(date)!!
    m.resume(other)
    ok(m.finish(stale,other,Result.success(listOf(a)),30,now)==null && !m.requestDialog(owner), "auth version change invalidates")
    ok(m.finish(m.beginRefresh(date)!!,other,Result.success(listOf(a)),30,now)!!.dueCount==1, "new session reminder isolation")
    val midnight = m.beginRefresh(date)!!
    m.requestDialog(other)
    val newNow = Instant.parse("2026-11-25T21:00:00Z")
    val retry = m.finish(midnight,other,Result.success(listOf(a)),30,newNow)!!
    ok(retry.retryNow && retry.delayMillis==1L && m.state.value.dialogLoading && m.state.value.dialog==null, "midnight discard and retry")
    m.finish(m.beginRefresh(date.plusDays(1))!!,other,Result.success(listOf(b)),30,newNow)
    ok(m.state.value.dialog==listOf(b) && !m.state.value.dialogLoading, "fresh date delivered")
    val mismatch = m.beginRefresh(date.plusDays(1))!!
    ok(m.finish(mismatch,owner,Result.success(listOf(a)),30,newNow)==null && m.state.value.dialog==null && m.beginRefresh(date)==null, "owner mismatch clears state")
    m.resume(other)
    m.requestDialog(other)
    m.finish(m.beginRefresh(date)!!,other,Result.success(listOf(a)),30,now)
    val oldDialog = m.state.value.dialog!!
    ok(!m.canRead(oldDialog,other,date.plusDays(1)), "old dialog cannot mark after midnight")
    m.finish(m.beginRefresh(date)!!,other,Result.success(listOf(b)),30,now)
    val freshDialog = m.state.value.dialog!!
    ok(freshDialog == listOf(b) && !m.canRead(oldDialog,other,date) && m.canRead(freshDialog,other,date), "refresh replaces dialog")
    val next = m.beginRefresh(date.plusDays(1))!!
    ok(m.state.value.dialog == null && m.state.value.dialogLoading, "new day hides old snapshot")
    m.finish(next,other,Result.success(listOf(b)),30,newNow)
    ok(m.state.value.dialog == listOf(b) && m.canRead(m.state.value.dialog!!,other,date.plusDays(1)), "new-day snapshot accepted")
    val failedRefresh = m.finish(m.beginRefresh(date.plusDays(1))!!,other,Result.failure(IllegalStateException()),30,newNow)!!
    ok(failedRefresh.dialogFailed && m.state.value.dialog == null && m.state.value.readFailed, "failed refresh dismisses dialog")
    val scheduled = b.copy(id="scheduled", isReminderNote=true, reminderDate=date.plusDays(1).toString())
    val nm = NotificationsViewModel()
    nm.resume(owner)
    nm.requestDialog(owner)
    val early = nm.finish(nm.beginRefresh(date)!!, owner, Result.success(listOf(scheduled)), 1440, now)!!
    ok(early.dueCount==0 && nm.state.value.unread==0 && nm.state.value.dialog!!.isEmpty(), "future reminder hidden and silent")
    val due = nm.finish(nm.beginRefresh(date.plusDays(1))!!, owner, Result.success(listOf(scheduled)), 0, newNow)!!
    ok(due.dueCount==0 && nm.state.value.unread==0 && nm.state.value.dialog!!.isEmpty(), "due reminder reserved for popup, not ordinary alerts")
    val again = nm.finish(nm.beginRefresh(date.plusDays(1))!!, owner, Result.success(listOf(scheduled)), 0, newNow)!!
    ok(again.dueCount==0 && nm.state.value.unread==0, "no repeat in session")
    val afterRead = nm.finish(nm.beginRefresh(date.plusDays(1))!!, owner, Result.success(listOf(scheduled.copy(isRead=true))), 0, newNow)!!
    ok(afterRead.dueCount==0 && nm.state.value.unread==0, "read scheduled note quiet")
    m.clearView()
    ok(!m.requestDialog(other), "destroy clears owner")
    println("NotificationsViewModel: $count / $count PASSED")
}
