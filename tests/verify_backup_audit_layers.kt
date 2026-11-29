import android.content.ContentValues
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import com.altamam.app.data.local.*
import com.altamam.app.model.DomainException
import org.json.JSONArray
import org.json.JSONObject
private data class Query(val sql:String,val args:List<String>?,val columns:List<String>,val rows:List<List<Any?>>)
private class TestDb(vararg queries:Query):SQLiteDatabase(){
    private val queue=ArrayDeque(queries.toList()); private var opened=0; private var closed=0
    var inserts=0; private set
    override fun rawQuery(sql:String,args:Array<String>?):Cursor {
        val q=queue.removeFirst(); check(sql.contains(q.sql)&&args?.toList()==q.args){"Unexpected query: $sql"}; opened++
        return object:Cursor {
            private var pos=-1
            override val columnNames=q.columns.toTypedArray()
            override fun getColumnIndexOrThrow(name:String)=q.columns.indexOf(name).also{check(it>=0)}
            override fun moveToNext():Boolean {pos++;return pos<q.rows.size}
            override fun getString(i:Int)=q.rows[pos][i]?.toString()?:""
            override fun getLong(i:Int)=(q.rows[pos][i] as Number).toLong()
            override fun getDouble(i:Int)=(q.rows[pos][i] as Number).toDouble()
            override fun isNull(i:Int)=q.rows[pos][i]==null
            override fun getType(i:Int)=when(q.rows[pos][i]){null->0;is Int,is Long->1;is Double->2;is String->3;else->4}
            override fun close(){closed++}
        }
    }
    override fun insertOrThrow(table:String,nullColumnHack:String?,values:ContentValues):Long {check(table=="audit_logs");return (++inserts).toLong()}
    override fun beginTransaction():Unit=error("Helper started transaction")
    override fun endTransaction():Unit=error("Helper ended transaction")
    override fun setTransactionSuccessful():Unit=error("Helper committed")
    fun verify(){check(queue.isEmpty()&&opened==closed)}
}
private fun row(vararg values:Pair<String,Any?>)=JSONObject().apply{for((k,v) in values)put(k,v?:JSONObject.NULL)}
private fun arr(vararg rows:JSONObject)=JSONArray().apply{rows.forEach{put(it)}}
fun main(){
    val columns=listOf("id")+AUDIT_EVENT_COLUMNS
    val event=listOf("action","user","actor","target","date","before","after","tx")
    val marker=auditDeletionKey(event)
    check(marker.startsWith(AUDIT_DELETION_PREFIX)&&marker.length==AUDIT_DELETION_PREFIX.length+64)
    check(auditDeletionKey(listOf("a","bc"))!=auditDeletionKey(listOf("ab","c")))
    check(auditDeletionKey(listOf(null))!=auditDeletionKey(listOf("")))
    check(parseAuditDeletionMarker(marker,"2")==2)
    check(runCatching{parseAuditDeletionMarker(marker,"0")}.exceptionOrNull() is DomainException)
    check(runCatching{parseAuditDeletionMarker(AUDIT_DELETION_PREFIX+"bad","1")}.exceptionOrNull() is DomainException)
    val logs=TestDb(Query("ORDER BY id DESC LIMIT",listOf("5"),columns,listOf(listOf(9L)+event)),Query("WHERE action_name LIKE",List(7){"%actor%"}+listOf("actor","10"),columns,emptyList()))
    val found=readAuditLogs(logs,"",5).single();check(found.id==9L&&found.transactionId=="tx")
    check(readAuditLogs(logs," actor ",10).isEmpty());logs.verify()
    val incoming=arr(*Array(4){i -> row("id" to i+1, *AUDIT_EVENT_COLUMNS.zip(event).toTypedArray())})
    val merge=TestDb(Query("FROM audit_logs",null,AUDIT_EVENT_COLUMNS,listOf(event)),Query("FROM system_meta",listOf(AUDIT_DELETION_PREFIX,"audit_deleted_sha256;"),listOf("meta_key","meta_value"),listOf(listOf(marker,"2"))))
    check(mergeBackupAudit(merge,incoming)==AuditMergeSummary(1,2,1));merge.verify();check(merge.inserts==1)
    // Multiplicity must be preserved, even when identical local events share a key.
    val duplicateMerge=TestDb(Query("FROM audit_logs",null,AUDIT_EVENT_COLUMNS,listOf(event,event,event)),Query("FROM system_meta WHERE meta_key >= ? AND meta_key < ?",listOf(AUDIT_DELETION_PREFIX,"audit_deleted_sha256;"),listOf("meta_key","meta_value"),listOf(listOf(marker,"1"))))
    check(mergeBackupAudit(duplicateMerge,incoming)==AuditMergeSummary(3,1,0));duplicateMerge.verify();check(duplicateMerge.inserts==0)
    val malformedMarker=TestDb(Query("FROM system_meta",listOf(AUDIT_DELETION_PREFIX,"audit_deleted_sha256;"),listOf("meta_key","meta_value"),listOf(listOf(AUDIT_DELETION_PREFIX+"bad","1"))))
    check(runCatching { auditDeletionMarkers(malformedMarker) }.exceptionOrNull() is DomainException);malformedMarker.verify()
    println("Phase 21 audit stream/prefix: 2 scenario checks passed.")
    val snap=TestDb(Query("SELECT * FROM employees",null,listOf("id","n","d","nullable"),listOf(listOf("e",1L,2.5,null))))
    val data=captureBackupTable(snap,"employees").getJSONObject(0);snap.verify();check(data.getString("id")=="e"&&data.get("n")==1L&&data.get("d")==2.5&&data.isNull("nullable"))
    check(runCatching{captureBackupTable(TestDb(),"unknown")}.exceptionOrNull() is IllegalStateException)
    val blob=TestDb(Query("SELECT * FROM employees",null,listOf("blob"),listOf(listOf(byteArrayOf(1)))));check(runCatching{captureBackupTable(blob,"employees")}.exceptionOrNull() is DomainException);blob.verify()
    val users=Query("SELECT * FROM users",null,listOf("id","linked_employee_id","role","is_active","password_hash"),listOf(listOf("u","e","supervisor",1L,"live-hash")))
    val meta=Query("SELECT * FROM system_meta WHERE substr(meta_key,1,?)<>?",listOf(DAILY_PENDING_PREFIX.length.toString(),DAILY_PENDING_PREFIX),listOf("meta_key","meta_value"),listOf(listOf("last_rollover_date","old"),listOf("secure","live")))
    val payload=row("employees" to arr(row("id" to "e","is_active" to 1)),"users" to arr(row("id" to "evil")),"system_meta" to arr(row("meta_key" to "last_rollover_date","meta_value" to "new"),row("meta_key" to "secure","meta_value" to "evil")))
    val live=TestDb(users,meta,Query("SELECT * FROM reminder_notes",null,listOf("id"),listOf(listOf("live-note"))),Query("SELECT * FROM reminder_deliveries",null,listOf("note_id","user_id"),listOf(listOf("live-note","u"))));preserveLiveAccountsForAdminRestore(live,payload);live.verify();check(payload.getJSONArray("users").getJSONObject(0).getString("password_hash")=="live-hash")
    val m=payload.getJSONArray("system_meta");check(m.length()==2&&m.getJSONObject(0).getString("meta_value")=="live"&&m.getJSONObject(1).getString("meta_value")=="new")
    check(payload.getJSONArray("reminder_notes").getJSONObject(0).getString("id")=="live-note")
    check(payload.getJSONArray("reminder_deliveries").getJSONObject(0).getString("user_id")=="u")
    val conflict=TestDb(users);check(runCatching{preserveLiveAccountsForAdminRestore(conflict,row("employees" to arr(row("id" to "e","is_active" to 0))))}.exceptionOrNull() is DomainException);conflict.verify()
    // Phase 05H: strict source types and IDs, while allowing fields absent in old backups.
    fun valid(id: Any = 1L): JSONObject = row("id" to id, *AUDIT_EVENT_COLUMNS.zip(event).toTypedArray())
    fun reject(value: JSONArray) = check(runCatching { validateBackupAuditRows(value) }.exceptionOrNull() is DomainException)
    validateBackupAuditRows(arr(valid(1), valid(2L)))
    validateBackupAuditRows(arr(row("id" to 3L, "action_name" to "قديم", "actor_name" to "النظام", "target_display" to "اختبار", "created_at" to "old")))
    reject(arr(valid(1), valid(1L)))
    reject(arr(valid(0)))
    reject(arr(valid(-1)))
    reject(arr(valid("1")))
    reject(arr(valid(1.0)))
    reject(arr(valid().put("id", JSONObject.NULL)))
    reject(arr(valid().put("action_name", JSONObject.NULL)))
    reject(arr(valid().put("actor_name", 100)))
    reject(arr(valid().put("actor_user_id", 100)))
    reject(arr(valid().put("transaction_id", true)))
    reject(arr(valid().put("before_details", JSONObject.NULL)))
    reject(arr(valid().put("forged_role", "super_admin")))
    check(runCatching { parseAuditDeletionMarker("a".repeat(64), "1") }.exceptionOrNull() is DomainException)
    val unchanged=TestDb()
    check(runCatching { mergeBackupAudit(unchanged, arr(valid(1),valid(1L))) }.exceptionOrNull() is DomainException)
    unchanged.verify(); check(unchanged.inserts==0)
    // An old snapshot without transaction_id must match the actual SQL NULL, not create a duplicate.
    val oldEvent=listOf("قديم",null,"النظام","اختبار","old","","",null)
    val legacyMerge=TestDb(Query("FROM audit_logs",null,AUDIT_EVENT_COLUMNS,listOf(oldEvent)),Query("FROM system_meta",listOf(AUDIT_DELETION_PREFIX,"audit_deleted_sha256;"),listOf("meta_key","meta_value"),emptyList()))
    check(mergeBackupAudit(legacyMerge,arr(row("id" to 3L,"action_name" to "قديم","actor_name" to "النظام","target_display" to "اختبار","created_at" to "old")))==AuditMergeSummary(1,0,0))
    legacyMerge.verify();check(legacyMerge.inserts==0)
    var shapeCount = 0
    fun shape(version: Int): JSONObject = JSONObject().apply {
        for (table in BACKUP_TABLES) {
            if (version < 5 && table in V5_BACKUP_TABLES || version < 7 && table in V7_BACKUP_TABLES || version < 8 && table in V8_BACKUP_TABLES) continue
            put(table, JSONArray())
        }
    }
    fun shapeCheck(ok: Boolean) { check(ok); shapeCount++ }
    for (version in 3..8) {
        val legacy = shape(version)
        validateBackupTableShape(legacy, version)
        shapeCheck(BACKUP_TABLES.all { legacy.optJSONArray(it) != null })
    }
    for ((version, table) in listOf(3 to "import_runs", 5 to "excluded_attendance", 7 to "employees", 8 to "reminder_deliveries")) {
        for (invalid in listOf(JSONObject.NULL, "bad", JSONObject(), 3)) {
            val corrupt = shape(version).put(table, invalid)
            shapeCheck(runCatching { validateBackupTableShape(corrupt, version) }.exceptionOrNull() is DomainException)
            shapeCheck(corrupt.get(table) === invalid || corrupt.get(table) == invalid)
        }
    }
    shapeCheck(runCatching { validateBackupTableShape(shape(7).put("employees", null), 7) }.exceptionOrNull() is DomainException)
    val unknown = shape(3).put("unknown_table", JSONArray())
    shapeCheck(runCatching { validateBackupTableShape(unknown, 3) }.exceptionOrNull() is DomainException)
    shapeCheck(unknown.optJSONArray("import_runs") == null)
    println("Phase 06E backup table shape: $shapeCount checks passed (JSON doubles).")
    println("Phase 05H: 17 audit validation/merge scenario checks passed.")
    println("Backup/audit layers: 15 scenario checks passed (test-only JSON and SQLite doubles).")
}
