import com.altamam.app.model.*
import com.altamam.app.ui.state.*
fun main() {
    val user = UserAccount("u", "user", "user@example.invalid", "User", UserRole.SUPERVISOR, "p", true, false, "", "", 2L)
    val own = user.id to user.authVersion
    val other = "other" to 2L
    val original = AppSettings(notificationToneUri = "tone:old", arabicFontFamily = "CAIRO")
    val vm = SettingsViewModel()
    var count = 0
    fun test(name: String, block: () -> Unit) { vm.openView(user, original); block(); count++; println("PASS $name") }
    test("load settings") { check(vm.state.value.saved == original && vm.state.value.draft.tone == "tone:old" && vm.state.value.linkedLabel.isNotEmpty()) }
    test("normalize unsupported options") { val bad = original.copy(themeMode="x",autoLogoutMinutes=99,notificationDurationSeconds=99); vm.openView(user,bad); val d=vm.state.value.draft; check(d.theme=="SYSTEM" && d.timeout==5 && d.duration==4 && vm.state.value.saved==bad) }
    test("inactive or missing user") { for(u in listOf(null,user.copy(isActive=false))) { vm.openView(u,original); check(!vm.matches(own)); check(vm.beginSave(own,"PAIRED")==null); check(!vm.openPassword(own)) } }
    test("owner and allowed options") { vm.edit(other){it.copy(theme="DARK")}; vm.edit(own){it.copy(timeout=999)}; check(vm.state.value.draft == SettingsDraft.from(original)); vm.edit(own){it.copy(theme="DARK",timeout=30,duration=6,sound=false)}; check(vm.state.value.draft.theme=="DARK" && !vm.state.value.draft.sound) }
    test("lead validation and boundaries") { for(x in listOf("-1","1441","abc","99999999999999999")){vm.edit(own){it.copy(lead=x)};check(vm.leadMinutes()==null && vm.beginSave(own,"PAIRED")==null)}; for((x,n) in listOf("" to 0,"0" to 0," 1440 " to 1440)){vm.edit(own){it.copy(lead=x)};check(vm.leadMinutes()==n)} }
    test("save fixed font and local configuration") { vm.edit(own){it.copy(theme="DARK",timeout=10,lead="15",duration=2,sound=false)}; val t=vm.beginSave(own,"PAIRED")!!; check(t.updated==original.copy(themeMode="DARK",autoLogoutMinutes=10,notificationLeadMinutes=15,notificationDurationSeconds=2,notificationSoundEnabled=false,arabicFontFamily="PAIRED")) }
    test("save locks edits and actions") { val t=vm.beginSave(own,"PAIRED")!!; vm.edit(own){it.copy(theme="DARK")};check(vm.state.value.draft.theme=="SYSTEM" && vm.beginSave(own,"PAIRED")==null && vm.beginTone(own)==null && !vm.openPassword(own)); check(vm.finishSave(t,own,true)) }
    test("save failure retains draft") { vm.edit(own){it.copy(theme="DARK")}; val t=vm.beginSave(own,"PAIRED")!!;check(vm.finishSave(t,own,false));check(vm.state.value.saved==original && vm.state.value.draft.theme=="DARK");check(vm.beginSave(own,"PAIRED")!=null) }
    test("successful save and duplicate completion") { vm.edit(own){it.copy(theme="LIGHT")};val t=vm.beginSave(own,"PAIRED")!!;check(vm.finishSave(t,own,true));check(vm.state.value.saved.themeMode=="LIGHT" && !vm.state.value.busy);check(!vm.finishSave(t,own,true)) }
    test("stale save rejected") { val t=vm.beginSave(own,"PAIRED")!!;check(!vm.finishSave(t,other,true));vm.openView(user,original);check(!vm.finishSave(t,own,true));check(vm.state.value.saved==original) }
    test("linked response owner and token") { val t=vm.beginLinked(own)!!;check(vm.beginLinked(own)==null && !vm.finishLinked(t,other,"wrong"));check(vm.finishLinked(t,own,"correct") && vm.state.value.linkedLabel=="correct");check(!vm.finishLinked(t,own,"duplicate")) }
    test("unlinked account") { vm.openView(user.copy(linkedEmployeeId=null),original);check(vm.beginLinked(own)==null && vm.state.value.linkedLabel.isEmpty()) }
    test("tone cancel and empty selection") { val a=vm.beginTone(own)!!;check(vm.beginTone(own)==null && vm.beginSave(own,"PAIRED")==null);check(vm.finishTone(a,own,null) && vm.state.value.draft.tone=="tone:old");val b=vm.beginTone(own)!!;check(vm.finishTone(b,own,"") && vm.state.value.draft.tone.isEmpty()) }
    test("stale tone result") { val a=vm.beginTone(own)!!;vm.openView(user,original); val b=vm.beginTone(own)!!;check(!vm.finishTone(a,own,"old") && !vm.finishTone(b,other,"wrong"));check(vm.finishTone(b,own,"tone:new") && vm.state.value.draft.tone=="tone:new") }
    test("password duplicate prevention") { check(vm.openPassword(own));check(!vm.openPassword(own) && vm.beginSave(own,"PAIRED")==null); val t=vm.beginPassword(own,own)!!;check(vm.beginPassword(own,own)==null);vm.closePassword(own);check(vm.state.value.passwordOwner==own);check(vm.finishPassword(t,false));check(vm.state.value.passwordOwner==own && !vm.state.value.changingPassword) }
    test("password success after session invalidation") { check(vm.openPassword(own));check(vm.beginPassword(own,other)==null);val t=vm.beginPassword(own,own)!!;check(vm.finishPassword(t,true));check(vm.state.value.passwordOwner==null && !vm.state.value.busy);check(!vm.finishPassword(t,true)) }
    test("clear invalidates pending operations") { val t=vm.beginLinked(own)!!;check(vm.openPassword(own));val p=vm.beginPassword(own,own)!!;vm.clearView();check(!vm.finishLinked(t,own,"old") && !vm.finishPassword(p,true) && vm.state.value.user==null && !vm.matches(own)) }
    test("discard unsaved draft with owner guard") { check(!vm.state.value.hasUnsavedChanges); vm.edit(own){it.copy(theme="DARK",lead="1441")}; check(vm.state.value.hasUnsavedChanges && vm.state.value.leadMinutes==null); check(!vm.discardDraft(other)); check(vm.discardDraft(own)); check(!vm.state.value.hasUnsavedChanges && vm.state.value.saved==original); check(!vm.discardDraft(own)) }
    test("discard blocked during save or tone or password") { vm.edit(own){it.copy(theme="DARK")}; val s=vm.beginSave(own,"PAIRED")!!; check(!vm.discardDraft(own)); check(vm.finishSave(s,own,false)); val t=vm.beginTone(own)!!; check(!vm.discardDraft(own)); check(vm.finishTone(t,own,null)); check(vm.openPassword(own)); check(!vm.discardDraft(own)); vm.closePassword(own); check(vm.discardDraft(own)) }
    test("successful save normalizes draft; failure retains changes") { vm.edit(own){it.copy(lead=" 0015 ")}; val a=vm.beginSave(own,"PAIRED")!!; check(vm.finishSave(a,own,false)); check(vm.state.value.hasUnsavedChanges && vm.state.value.draft.lead==" 0015 "); val b=vm.beginSave(own,"PAIRED")!!; check(vm.finishSave(b,own,true)); check(!vm.state.value.hasUnsavedChanges && vm.state.value.draft.lead=="15") }
    test("discard stale session after view cleared") { vm.edit(own){it.copy(theme="DARK")}; vm.clearView(); check(!vm.discardDraft(own) && !vm.state.value.hasUnsavedChanges) }
    println("$count settings ViewModel scenarios passed")
}
