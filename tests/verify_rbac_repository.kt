import android.content.Context
import android.content.ContentValues
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import com.altamam.app.data.AlTamamRepository
import com.altamam.app.data.local.AlTamamDbHelper
import com.altamam.app.model.*
import com.altamam.app.security.SessionManager

// Execute the real repository authorization paths, with a fail-on-write database double.
private open class GuardDb(private val accounts: Map<String, UserAccount>, private val rawRole: String? = null, private val supervisorOnLeave: Boolean = false) : SQLiteDatabase() {
    var writes = 0
    var commits = 0
    var depth = 0
    override fun beginTransaction() { depth++ }
    override fun endTransaction() { depth-- }
    override fun setTransactionSuccessful() { commits++ }
    override fun insertOrThrow(table: String, nullColumnHack: String?, values: ContentValues): Long { writes++; error("unexpected insert") }
    override fun update(table: String, values: ContentValues, whereClause: String?, whereArgs: Array<String>?): Int { writes++; error("unexpected update") }
    override fun delete(table: String, whereClause: String?, whereArgs: Array<String>?): Int { writes++; error("unexpected delete") }
    override fun execSQL(sql: String) { writes++; error("unexpected SQL") }
    override fun rawQuery(sql: String, args: Array<String>?): Cursor {
        if (sql.contains("FROM effective_grant_members m JOIN leave_permission_grants g")) {
            check(args?.size == 5 && args[0] == "employee")
            return object : Cursor { override fun moveToFirst() = supervisorOnLeave }
        }
        val a = accounts[args?.firstOrNull()]
        val row: Map<String, String?> = when {
            sql.contains("SELECT * FROM users WHERE id") && a != null -> linkedMapOf(
                "id" to a.id, "username" to a.username, "internal_email" to a.internalEmail, "full_name" to a.fullName,
                "role" to (rawRole ?: a.role.dbValue), "linked_employee_id" to a.linkedEmployeeId,
                "is_active" to (if (a.isActive) "1" else "0"), "is_protected_root" to (if (a.isProtectedRoot) "1" else "0"),
                "created_at" to a.createdAt, "updated_at" to a.updatedAt, "auth_version" to a.authVersion.toString())
            sql.contains("SELECT is_active FROM employees") && args?.firstOrNull() == "employee" -> mapOf("is_active" to "1")
            sql.contains("SELECT 1 FROM users u LEFT JOIN employees") && a != null && a.hasValidRoleShape() && a.isActive && args?.get(1) == a.authVersion.toString() && args[2] == a.role.dbValue -> mapOf("1" to "1")
            else -> error("unexpected read: $sql")
        }
        val keys = row.keys.toList()
        return object : Cursor {
            override fun moveToFirst() = true
            override fun getColumnIndexOrThrow(name: String) = keys.indexOf(name).also { check(it >= 0) }
            // Android Cursor.getString is nullable for a SQL NULL (the test stub declares non-null).
            override fun getString(i: Int): String = row[keys[i]] ?: ""
            override fun isNull(i: Int) = row[keys[i]] == null
            override fun getInt(i: Int) = getString(i).toInt()
            override fun getLong(i: Int) = getString(i).toLong()
        }
    }
}
private fun account(id: String, role: UserRole, root: Boolean = role == UserRole.SUPER_ADMIN, active: Boolean = true, link: String? = if (role != UserRole.SUPER_ADMIN) "employee" else null) =
    UserAccount(id,id,"$id@example.invalid",id,role,link,active,root,"t","t",1L)
fun main() {
    var count = 0
    val supervisor = account("sup",UserRole.SUPERVISOR)
    val admin = account("admin",UserRole.ADMIN)
    val root = account("root",UserRole.SUPER_ADMIN)
    val otherAdmin = account("other",UserRole.ADMIN)
    fun denial(name: String, actor: UserAccount?, target: UserAccount? = null, rawRole: String? = null, expected: String? = null, supervisorOnLeave: Boolean = false, action: (AlTamamRepository)->Unit) {
        val context = Context(); val session = SessionManager(context)
        if (actor != null) session.startSession(actor)
        val db = GuardDb(listOfNotNull(actor,target).associateBy { it.id },rawRole,supervisorOnLeave)
        val helper = AlTamamDbHelper(context); helper.testDatabase = db
        val repository = AlTamamRepository(context,helper,session)
        val failure = runCatching { action(repository) }.exceptionOrNull()
        check(failure is DomainException) { "$name: expected domain rejection, got $failure" }
        if (expected != null) check(failure.message?.contains(expected) == true) { "$name: wrong denial: ${failure.message}" }
        check(db.writes == 0 && db.commits == 0 && db.depth == 0) { "$name: denied operation wrote or committed" }
        count++; println("PASS $name")
    }
    val sensitive: Map<String,(AlTamamRepository)->Unit> = linkedMapOf(
        "list users" to { it.listUsers() }, "create account" to { it.createUser("new",UserRole.ADMIN,"Name",null,"abc123","abc123") },
        "edit user" to { it.updateUser(admin.id,"New",null,admin) }, "toggle user" to { it.setUserActive(admin.id,false,admin) },
        "reset user" to { it.resetUserPassword(admin.id,"abc123","abc123",admin) }, "delete user" to { it.deleteUser(admin.id,admin) },
        "delete audit" to { it.deleteAuditLog(1,"abc123") }, "daily config" to { it.configureDailyBackup("123456789012") },
        "daily status" to { it.dailyBackupStatus() }, "daily read" to { it.readDailyBackup() },
        "create backup" to { it.createEncryptedBackup("abc123") }, "read safety" to { it.readPreRestoreSafetyBackup() },
        "verify backup" to { it.verifyBackup(byteArrayOf(),"abc123") }, "restore password" to { it.verifyRestoreOperatorPassword("abc123") },
        "restore" to { it.restoreEncryptedBackup(byteArrayOf(),"abc123","abc123") }
    )
    denial("supervisor on leave: session",supervisor,expected="الإجازة المعتمدة",supervisorOnLeave=true) { it.requireActiveSession() }
    denial("admin on leave: session",admin,expected="الإجازة المعتمدة",supervisorOnLeave=true) { it.requireActiveSession() }
    denial("unlinked admin",admin.copy(linkedEmployeeId=null)) { it.requireActiveSession() }
    for ((name,action) in sensitive) { denial("supervisor: $name",supervisor,expected="لا تملك الصلاحية",action=action); denial("anonymous: $name",null,expected="يجب تسجيل الدخول",action=action) }
    for (name in listOf("delete audit","daily config","daily status","daily read","create backup","read safety")) denial("admin: $name",admin,expected="لا تملك الصلاحية",action=sensitive.getValue(name))
    for (target in listOf(root,otherAdmin)) {
        denial("admin edit ${target.role}",admin,target) { it.updateUser(target.id,"Name",null,target) }
        denial("admin toggle ${target.role}",admin,target) { it.setUserActive(target.id,false,target) }
        denial("admin reset ${target.role}",admin,target) { it.resetUserPassword(target.id,"abc123","abc123",target) }
        denial("admin delete ${target.role}",admin,target) { it.deleteUser(target.id,target) }
    }
    denial("admin create root",admin) { it.createUser("new",UserRole.SUPER_ADMIN,"Name",null,"abc123","abc123") }
    denial("root create root",root) { it.createUser("new",UserRole.SUPER_ADMIN,"Name",null,"abc123","abc123") }
    denial("invalid root flag",root.copy(isProtectedRoot=false)) { it.requireActiveSession() }
    denial("invalid root link",root.copy(linkedEmployeeId="employee")) { it.requireActiveSession() }
    denial("protected admin",admin.copy(isProtectedRoot=true)) { it.requireActiveSession() }
    denial("disabled admin",admin.copy(isActive=false)) { it.requireActiveSession() }
    denial("unlinked supervisor",supervisor.copy(linkedEmployeeId=null)) { it.requireActiveSession() }
    denial("unknown persisted role",supervisor,rawRole="unexpected") { it.requireActiveSession() }
    for (actor in listOf(supervisor, admin)) {
        denial("${actor.role}: exceptional preview",actor,expected="الاستدراك الاستثنائي محصور") {
            it.previewPastCorrectionImpact("employee","2025-01-01","2025-01-01","status-present","reason",true)
        }
        denial("${actor.role}: exceptional commit",actor,expected="الاستدراك الاستثنائي محصور") {
            it.applyPastCorrection("employee","2025-01-01","2025-01-01","status-present","reason",true,"signature")
        }
    }
    for (actor in listOf(supervisor,admin,root)) {
        val context = Context(); val session = SessionManager(context); val bound = session.startSession(actor)
        val db = GuardDb(mapOf(actor.id to actor)); val helper = AlTamamDbHelper(context); helper.testDatabase = db
        check(AlTamamRepository(context,helper,session).requireActiveSession() == bound)
        check(db.writes == 0 && db.depth == 0); count++; println("PASS valid ${actor.role} session")
    }
    for (auditFails in listOf(false, true)) {
        val context = Context(); val session = SessionManager(context); session.startSession(admin)
        var audited = false
        val db = object : SQLiteDatabase() {
            override fun insert(table: String, nullColumnHack: String?, values: ContentValues): Long {
                check(table == "audit_logs" && session.binding() == null)
                audited = true
                session.startSession(root)
                if (auditFails) error("simulated audit failure")
                return 1L
            }
        }
        val helper = AlTamamDbHelper(context); helper.testDatabase = db
        AlTamamRepository(context, helper, session).logout()
        check(audited && session.binding()?.userId == root.id)
        count++; println("PASS logout revokes before audit; new session survives (auditFails=$auditFails)")
    }
    for (mode in listOf("duplicate", "readback-failure", "revoked", "success")) {
        val context = Context(); val session = SessionManager(context); session.startSession(admin)
        val db = object : GuardDb(mapOf(admin.id to admin)) {
            override fun rawQuery(sql: String, args: Array<String>?): Cursor {
                if (sql.contains("SELECT 1 FROM shifts WHERE name")) {
                    check(depth == 1 && args?.single() == "New")
                    return object : Cursor { override fun moveToFirst() = mode == "duplicate" }
                }
                if (sql.contains("FROM shifts s WHERE s.id = ?")) {
                    check(depth == 1 && args?.size == 1)
                    val id = args!!.single()
                    return object : Cursor {
                        override fun moveToFirst() = mode != "readback-failure"
                        override fun getString(i: Int) = if (i == 0) id else "New"
                        override fun getInt(i: Int) = 0
                    }
                }
                return super.rawQuery(sql,args)
            }
            override fun insertOrThrow(table: String, nullColumnHack: String?, values: ContentValues): Long {
                check(depth == 1 && table == "shifts"); writes++; return 1L
            }
            override fun insert(table: String, nullColumnHack: String?, values: ContentValues): Long {
                check(depth == 1 && table == "audit_logs"); writes++
                if (mode == "revoked") session.clearSession()
                return 1L
            }
        }
        val helper = AlTamamDbHelper(context); helper.testDatabase = db
        val result = runCatching { AlTamamRepository(context,helper,session).addShift("New") }
        if (mode == "success") {
            check(result.getOrThrow().name == "New" && db.commits == 1 && db.writes == 2)
        } else {
            check(result.exceptionOrNull() is DomainException && db.commits == 0)
            check(db.writes == if (mode == "duplicate") 0 else 2)
        }
        check(db.depth == 0)
        count++; println("PASS atomic shift creation: $mode")
    }
    for (mode in listOf("zero-row", "revoked", "success")) {
        val context = Context(); val session = SessionManager(context); session.startSession(admin)
        val db = object : GuardDb(mapOf(admin.id to admin, supervisor.id to supervisor)) {
            override fun update(table: String, values: ContentValues, whereClause: String?, whereArgs: Array<String>?): Int {
                check(depth == 1 && table == "users" && whereArgs?.single() == supervisor.id)
                writes++; return if (mode == "zero-row") 0 else 1
            }
            override fun insert(table: String, nullColumnHack: String?, values: ContentValues): Long {
                check(depth == 1 && table == "audit_logs"); writes++
                if (mode == "revoked") session.clearSession()
                return 1L
            }
        }
        val helper = AlTamamDbHelper(context); helper.testDatabase = db
        val result = runCatching { AlTamamRepository(context,helper,session).setUserActive(supervisor.id,false,supervisor) }
        if (mode == "success") check(result.isSuccess && db.commits == 1 && db.writes == 2)
        else check(result.exceptionOrNull() is DomainException && db.commits == 0 && db.writes == if (mode == "zero-row") 1 else 2)
        check(db.depth == 0); count++; println("PASS atomic account change: $mode")
    }
    for (mode in listOf("stale-code", "stale-name", "stale-shift", "duplicate-name", "consented-name", "audit-failure", "success")) {
        val context = Context(); val session = SessionManager(context); val bound = session.startSession(admin)
        var lookupReads = 0
        val db = object : GuardDb(mapOf(admin.id to admin)) {
            override fun rawQuery(sql: String, args: Array<String>?): Cursor {
                val rows: List<List<String>> = when {
                    sql.contains("FROM employee_code_registry UNION") -> if (mode == "stale-code") listOf(listOf("002")) else emptyList()
                    sql.contains("SELECT TRIM(full_name)") -> if (mode == "stale-name") listOf(listOf("أحمد محمد علي سالم")) else emptyList()
                    sql.contains("FROM shifts s") -> listOf(listOf(if(mode == "stale-shift") "new" else "s", "الأول", "0", "0"))
                    else -> return super.rawQuery(sql,args)
                }
                check(depth == 1); lookupReads++
                return object : Cursor {
                    var pos = -1
                    override fun moveToNext(): Boolean { pos++; return pos < rows.size }
                    override fun getString(i: Int) = rows[pos][i]
                    override fun getInt(i: Int) = getString(i).toInt()
                }
            }
            override fun insertOrThrow(table: String, nullColumnHack: String?, values: ContentValues): Long {
                check(depth == 1 && table in setOf("import_runs","employees","employee_history","import_row_results")); writes++; return 1L
            }
            override fun insert(table: String, nullColumnHack: String?, values: ContentValues): Long {
                check(depth == 1 && table == "audit_logs"); writes++
                return if (mode == "audit-failure") -1L else 1L
            }
        }
        val name = "أحمد محمد علي سالم"
        val rows = listOf(
            ImportRowCandidate(2,"001","رقيب",name,"الأول","s",false,false,false,null),
            ImportRowCandidate(3,"002","رقيب",if(mode in listOf("duplicate-name","consented-name")) name else "محمد علي سالم أحمد","الأول","s",false,mode == "consented-name",false,null)
        )
        val preview = ImportPreviewResult(2, rows, emptyList(), emptyList(), rows.filter { it.duplicateNameWarning }, admin.id, admin.authVersion, bound.sessionId)
        val helper = AlTamamDbHelper(context); helper.testDatabase = db
        val result = runCatching { AlTamamRepository(context,helper,session).commitExcelImport(preview) }
        if (mode in listOf("success","consented-name")) check(result.getOrThrow().importedCount == 2 && db.commits == 1)
        else check(result.exceptionOrNull() is DomainException && db.commits == 0) { "$mode: $result" }
        check(lookupReads == 3 && db.depth == 0); count++; println("PASS import transaction: $mode")
    }
    for (mode in listOf("success", "revoked", "disabled")) {
        val context = Context(); val session = SessionManager(context); session.startSession(admin)
        var read = false
        val db = object : GuardDb(mapOf(admin.id to admin)) {
            override fun rawQuery(sql: String, args: Array<String>?): Cursor {
                if (sql.contains("AND NOT EXISTS (SELECT 1 FROM daily_attendance d")) {
                    read = true
                    if (mode == "revoked") session.clearSession()
                    return object : Cursor { override fun moveToNext() = false }
                }
                if (read && mode == "disabled" && sql.contains("SELECT 1 FROM users u LEFT JOIN employees")) {
                    return object : Cursor { override fun moveToFirst() = false }
                }
                return super.rawQuery(sql,args)
            }
        }
        val helper = AlTamamDbHelper(context); helper.testDatabase = db
        val result = runCatching { AlTamamRepository(context,helper,session).getAttendanceGapsForDate("2026-11-26") }
        check(read && db.writes == 0 && db.depth == 0)
        if (mode == "success") check(result.getOrThrow().isEmpty())
        else check(result.exceptionOrNull() is DomainException)
        count++; println("PASS daily gap read authorization: $mode")
    }
    for (operation in listOf("status", "daily", "safety")) for (mode in listOf("success", "revoked", "replaced")) {
        val folder = java.nio.file.Files.createTempDirectory("backup-session-test").toFile()
        try {
            val bytes = ByteArray(100) { it.toByte() }
            java.io.File(folder, "daily_backups").apply { mkdir() }
            java.io.File(folder, "daily_backups/daily_2026-11-26.altamam").writeBytes(bytes)
            java.io.File(folder, "pre_restore_1.altamam").writeBytes(bytes)
            var onRead: (() -> Unit)? = null
            val context = object : Context() {
                override val noBackupFilesDir: java.io.File get() {
                    onRead?.let { action -> onRead = null; action() }
                    return folder
                }
            }
            val session = SessionManager(context); session.startSession(root)
            val db = GuardDb(mapOf(root.id to root)); val helper = AlTamamDbHelper(context); helper.testDatabase = db
            val repository = AlTamamRepository(context, helper, session)
            var read = false
            onRead = { read = true; when (mode) { "revoked" -> session.clearSession(); "replaced" -> { session.clearSession(); session.startSession(root) } } }
            val result = runCatching { when (operation) {
                "status" -> repository.dailyBackupStatus()
                "daily" -> repository.readDailyBackup(0)
                else -> repository.readPreRestoreSafetyBackup(0)
            } }
            check(read && db.writes == 0 && db.depth == 0)
            if (mode == "success") {
                val value = result.getOrThrow()
                if (operation == "status") check((value as String).contains("daily_2026-11-26.altamam"))
                else check((value as ByteArray).contentEquals(bytes))
            } else check(result.exceptionOrNull() is DomainException) { "$operation $mode: $result" }
            count++; println("PASS backup read authorization: $operation $mode")
        } finally { folder.deleteRecursively() }
    }
    check(UserRole.entries.all { UserRole.fromDb(it.dbValue) == it })
    check(runCatching { UserRole.fromDb("unexpected") }.exceptionOrNull() is DomainException)
    count++; println("PASS strict role decoding")
    println("$count repository RBAC scenarios passed")
}
