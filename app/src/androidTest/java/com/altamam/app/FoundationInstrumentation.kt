package com.altamam.app

import android.app.Activity
import android.app.Instrumentation
import android.database.sqlite.SQLiteConstraintException
import android.database.sqlite.SQLiteDatabase
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.graphics.pdf.PdfRenderer
import android.graphics.Bitmap
import com.altamam.app.model.Employee
import com.altamam.app.model.EmployeePeriodReport
import com.altamam.app.model.AttendanceStatus
import com.altamam.app.model.StatusReportBucket
import com.altamam.app.util.PdfReportExporter
import java.io.File
import java.time.LocalDate
import com.altamam.app.data.local.AlTamamDbHelper
import java.util.UUID

/** Runs against separately named, disposable databases only. No production data or account is used. */
class FoundationInstrumentation : Instrumentation() {
    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        partitionName = arguments?.getString("ci_partition") ?: "full"
        restartProbe = arguments?.getString("restart_probe")
        restartNonce = arguments?.getString("restart_nonce")
        start()
    }

    private var activeCheck = "initialization"
    private var partitionName = "full"
    private var restartProbe: String? = null
    private var restartNonce: String? = null
    private var selectedChecks: Set<String>? = null
    private val partitions = mapOf(
        "attendance" to setOf("RepositoryAttendanceChecks"),
        "repository" to setOf("RepositoryFoundationChecks", "MandatoryAttendanceChecks", "MandatorySecondChecks", "QuickAttendanceInstrumentationChecks", "PreLinkRequirementsChecks"),
        "foundation" to setOf("exerciseFreshDatabase", "exerciseUpgrade", "ReminderMigrationChecks", "exerciseCorruptionPreservation", "MembershipInstrumentationChecks", "exerciseArabicPdf", "exerciseBackupDirectoryDurability", "exerciseExcelXmlSecurity", "exerciseSyncKeyStore", "MigrationApprovalKeyChecks")
    )

    // The acceptance APK contains only disposable synthetic data. Emit named checkpoints
    // and source frames, rather than dumping device state or credentials.
    private val completed = mutableListOf<String>()
    private fun evidence(): String = completed.joinToString(separator = "\n", postfix = "\n") { "PASS_STAGE: $it" }

    private fun runCheck(name: String, stageName: String, action: () -> Unit) {
        if (selectedChecks?.contains(name) == false) return
        activeCheck = name
        sendStatus(1, Bundle().apply { putString("altamam_stage", stageName) })
        val start = android.os.SystemClock.elapsedRealtime()
        sendStatus(1, Bundle().apply { putString("stream", "\nCI_CHECK_START: $name\n") })
        action()
        completed.add(stageName)
        val elapsed = android.os.SystemClock.elapsedRealtime() - start
        sendStatus(1, Bundle().apply { putString("stream", "\nCI_CHECK_PASS: $name (${elapsed}ms)\n") })
    }

    override fun onStart() {
        val result = Bundle()
        // Application initialization precedes onStart; use the isolated debug APK as well.
        if (targetContext.packageName != "com.altamam.app.acceptance") {
            result.putString("stream", "\nFAIL: isolated acceptance APK required.\n")
            finish(Activity.RESULT_CANCELED, result)
            return
        }
        if (restartProbe != null || restartNonce != null) {
            runRestartProbe(result)
            return
        }
        if (partitionName != "full") {
            selectedChecks = partitions[partitionName]
            if (selectedChecks == null) {
                result.putString("stream", "\nFAIL: unknown device partition.\n")
                finish(Activity.RESULT_CANCELED, result)
                return
            }
        }
        try {
            runCheck("exerciseFreshDatabase", "fresh-database") { exerciseFreshDatabase() }
            runCheck("exerciseUpgrade", "upgrade") { exerciseUpgrade() }
            runCheck("ReminderMigrationChecks", "reminder-migration") { ReminderMigrationChecks.run(targetContext) }
            runCheck("exerciseCorruptionPreservation", "corruption-preservation") { exerciseCorruptionPreservation() }
            runCheck("RepositoryFoundationChecks", "repository-foundation") { RepositoryFoundationChecks.run(targetContext) }
            runCheck("RepositoryAttendanceChecks", "repository-attendance") {
                RepositoryAttendanceChecks.run(targetContext) { name, elapsed ->
                    sendStatus(1, Bundle().apply { putString("stream", "\nCI_ATTENDANCE_TIMING: $name (${elapsed}ms)\n") })
                }
            }
            runCheck("MandatoryAttendanceChecks", "mandatory-attendance") { MandatoryAttendanceChecks.run(targetContext) }
            runCheck("MandatorySecondChecks", "mandatory-second") { MandatorySecondChecks.run(targetContext) }
            runCheck("MembershipInstrumentationChecks", "membership") { MembershipInstrumentationChecks.run(targetContext) }
            runCheck("QuickAttendanceInstrumentationChecks", "quick-attendance") { QuickAttendanceInstrumentationChecks.run(targetContext) }
            runCheck("PreLinkRequirementsChecks", "prelink") { PreLinkRequirementsChecks.run(targetContext) }
            runCheck("exerciseArabicPdf", "arabic-pdf") { exerciseArabicPdf() }
            runCheck("exerciseBackupDirectoryDurability", "backup-durability") { exerciseBackupDirectoryDurability() }
            runCheck("exerciseExcelXmlSecurity", "excel-xml") { exerciseExcelXmlSecurity() }
            runCheck("exerciseSyncKeyStore", "sync-keystore") { exerciseSyncKeyStore(); exerciseBaselineKeyStore() }
            runCheck("MigrationApprovalKeyChecks", "migration-approval-keystore") { MigrationApprovalKeyChecks.run(targetContext) }
            if (partitionName != "full") {
                result.putString("stream", "\n" + evidence() + "PASS: device partition $partitionName\n")
                finish(Activity.RESULT_OK, result)
                return
            }
            result.putString("stream", "\n" + evidence() + "PASS: fresh V8, corruption preservation, persistent reopen, real SQLiteOpenHelper V1 -> V8, invalid-date rejection, isolated repository RBAC, employee history, attendance/rollover/correction/import, report/analytics parity, read-only alerts, encrypted restore round-trip, T03/T04/T08–T15 isolated repository scenarios, T16–T26/T30 repository and Excel scenarios, J07 membership return, archive and encrypted restore, quick attendance atomic commit and rejection checks, Arabic PDF multipage rendering, embedded font marker and serialization revocation, backup directory durability, Excel XML security, sync AndroidKeyStore, migration approval AndroidKeyStore\n")
            finish(Activity.RESULT_OK, result)
        } catch (e: Throwable) {
            // Only fixed labels and source locations; never exception messages or fixture values.
            val frame = e.stackTrace.firstOrNull { it.className.startsWith("com.altamam.app.") }
            val location = frame?.let { "${it.className}.${it.methodName}:${it.lineNumber}" } ?: "unavailable"
            val approvalStage = (e as? com.altamam.app.data.local.MigrationApprovalStore.Rejected)?.stage?.name
            val detail = approvalStage?.let { " approval_stage=$it" }.orEmpty()
            result.putString("stream", "\n" + evidence() + "FAIL: $activeCheck type=${e.javaClass.simpleName} source=$location$detail\n")
            finish(Activity.RESULT_CANCELED, result)
        }
    }


    /** Explicit test-only mode, separate from the original sixteen-stage run. */
    private fun runRestartProbe(result: Bundle) {
        try {
            val mode=checkNotNull(restartProbe)
            val raw=checkNotNull(restartNonce)
            val nonce=UUID.fromString(raw)
            check(nonce.toString()==raw && nonce.version()==4 && nonce.variant()==2)
            check(partitionName=="full" && mode in setOf("prepare","verify"))
            val prepare=mode=="prepare"
            val account=com.altamam.app.security.AttendanceSyncQueue.AccountScope(nonce,UUID(0,3))
            val key=com.altamam.app.security.AttendanceSyncPreflight.Key(nonce,UUID(0,4),LocalDate.of(2026,12,10))
            val digest=com.altamam.app.security.AttendanceSyncPreflight.statusDigest(UUID(0,5))
            val local=com.altamam.app.security.AttendanceSyncPreflight.Observation(key,digest)
            val exact=com.altamam.app.security.AttendanceSyncPreflight.Remote(local,"2")
            val factory=com.altamam.app.security.SyncQueueKeyStore(targetContext)
            val identity=com.altamam.app.security.SyncQueueKeyStore.accountIdentity(account)
            val alias="altamam_attendance_baseline_v1_$identity"
            val folder=File(targetContext.noBackupFilesDir.canonicalFile,"attendance_baselines")
            val files=listOf(".baseline",".baseline.lock",".provision.lock").map{File(folder,identity+it)}
            val keys=java.security.KeyStore.getInstance("AndroidKeyStore").apply{load(null)}
            if(prepare) {
                check(!keys.containsAlias(alias) && files.none{it.exists()})
                factory.openBaseline(account,true).use {
                    check(it.persist(exact){true})
                    check(it.read(key)?.revision=="2")
                }
                MigrationApprovalKeyChecks.restartProbe(targetContext,nonce,true)
            } else {
                check(keys.getKey(alias,null)?.let{it.algorithm=="AES" && it.encoded==null}==true)
                factory.openBaseline(account,false).use {
                    check(it.read(key)?.revision=="2" && it.read(key)?.observation?.content==digest)
                    check(!it.persist(com.altamam.app.security.AttendanceSyncPreflight.Remote(local,"1")){true})
                }
                MigrationApprovalKeyChecks.restartProbe(targetContext,nonce,false)
                keys.deleteEntry(alias)
                files.forEach{if(it.exists()) check(it.delete())}
            }
            result.putString("stream","\nRESTART_PROBE_PASS: $mode $nonce pid=${android.os.Process.myPid()}\n")
            finish(Activity.RESULT_OK,result)
        } catch (failure: Throwable) {
            result.putString("stream","\nFAIL: restart-probe type=${failure.javaClass.simpleName}\n")
            finish(Activity.RESULT_CANCELED,result)
        }
    }

    /** Real device provider test, using only a unique disposable queue and key alias. */
    private fun exerciseSyncKeyStore() {
        val id = "acceptance-${UUID.randomUUID()}"
        val factory = com.altamam.app.security.SyncQueueKeyStore(targetContext)
        val alias = com.altamam.app.security.SyncQueueKeyStore.aliasFor(id)
        val folder = File(targetContext.noBackupFilesDir, "sync_checkpoints")
        val file = File(folder, "$id.sync")
        val store = java.security.KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        try {
            factory.open(id, true, 0).use { check(it.keys().isEmpty()) }
            factory.open(id, false, 0).use { check(it.keys().isEmpty()) }
            check(checkNotNull(store.getKey(alias, null)).encoded == null)
            val before = file.readBytes()
            store.deleteEntry(alias)
            check(runCatching { factory.open(id, false, 0).close() }.isFailure)
            check(runCatching { factory.open(id, true, 0).close() }.isFailure)
            check(file.readBytes().contentEquals(before))
        } finally {
            store.deleteEntry(alias)
            for (suffix in listOf(".sync", ".sync.lock", ".provision.lock")) File(folder, id + suffix).delete()
        }
    }


    /** Extend the existing foundation stage with the real Android baseline key
     * provider. Unique synthetic accounts only; never modify existing files. */
    private fun exerciseBaselineKeyStore() {
        val org = UUID.randomUUID()
        val account = com.altamam.app.security.AttendanceSyncQueue.AccountScope(org, UUID.randomUUID())
        val other = com.altamam.app.security.AttendanceSyncQueue.AccountScope(org, UUID.randomUUID())
        val key = com.altamam.app.security.AttendanceSyncPreflight.Key(org, UUID.randomUUID(), LocalDate.of(2026,12,10))
        val digest = com.altamam.app.security.AttendanceSyncPreflight.statusDigest(UUID.randomUUID())
        val local = com.altamam.app.security.AttendanceSyncPreflight.Observation(key,digest)
        val exact = com.altamam.app.security.AttendanceSyncPreflight.Remote(local,"1")
        val later = com.altamam.app.security.AttendanceSyncPreflight.Remote(local,"2")
        val folder = File(targetContext.noBackupFilesDir.canonicalFile,"attendance_baselines")
        val store = java.security.KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val identities = listOf(account,other).map { com.altamam.app.security.SyncQueueKeyStore.accountIdentity(it) }
        val aliases = identities.map { "altamam_attendance_baseline_v1_$it" }
        val files = identities.map { File(folder,"$it.baseline") }
        val suffixes = listOf(".baseline",".baseline.lock",".provision.lock")
        check(aliases.none { store.containsAlias(it) })
        check(identities.none { identity -> suffixes.any { File(folder,identity+it).exists() } })
        val factory = com.altamam.app.security.SyncQueueKeyStore(targetContext)
        try {
            factory.openBaseline(account,true).use {
                check(it.read(key)==null)
                check(!it.persist(exact){false})
                check(it.persist(exact){true})
                check(it.read(key)?.revision=="1")
                check(it.persist(later){true})
                check(!it.persist(exact){true})
            }
            factory.openBaseline(other,true).use { check(it.read(key)==null) }
            check(aliases.all { store.getKey(it,null)?.let { k -> k.algorithm=="AES" && k.encoded==null }==true })
            com.altamam.app.security.SyncQueueKeyStore(targetContext).openBaseline(account,false).use {
                check(it.read(key)?.revision=="2")
                check(it.read(key)?.observation?.content==digest)
            }
            val original=files[0].readBytes()
            check(original.copyOfRange(0,4).contentEquals("ATBE".toByteArray(Charsets.US_ASCII)))
            val damaged=original.copyOf()
            damaged[damaged.lastIndex]=(damaged.last().toInt() xor 1).toByte()
            files[0].writeBytes(damaged)
            check(runCatching { factory.openBaseline(account,false).close() }.isFailure)
            check(runCatching { factory.openBaseline(account,true).close() }.isFailure)
            check(files[0].readBytes().contentEquals(damaged))
            files[0].writeBytes(original)
            check(files[0].delete())
            check(runCatching { factory.openBaseline(account,false).close() }.isFailure)
            check(runCatching { factory.openBaseline(account,true).close() }.isFailure)
            check(!files[0].exists() && store.containsAlias(aliases[0]))
            files[0].writeBytes(original)
            factory.openBaseline(account,false).use { check(it.read(key)?.revision=="2") }
            store.deleteEntry(aliases[0])
            check(runCatching { factory.openBaseline(account,false).close() }.isFailure)
            check(runCatching { factory.openBaseline(account,true).close() }.isFailure)
            check(files[0].readBytes().contentEquals(original))
            check(!store.containsAlias(aliases[0]))
            factory.openBaseline(other,false).use { check(it.read(key)==null) }
        } finally {
            aliases.forEach { if(store.containsAlias(it)) store.deleteEntry(it) }
            identities.forEach { identity -> suffixes.forEach { File(folder,identity+it).delete() } }
        }
    }

    /** Exercise the Android parser itself with disposable OOXML fixtures. */
    private fun exerciseExcelXmlSecurity() {
        fun book(prefix: String): ByteArray {
            val output = java.io.ByteArrayOutputStream()
            java.util.zip.ZipOutputStream(output).use { zip ->
                fun entry(name: String, text: String) {
                    zip.putNextEntry(java.util.zip.ZipEntry(name))
                    zip.write(text.toByteArray(Charsets.UTF_8))
                    zip.closeEntry()
                }
                entry("xl/workbook.xml", prefix + """<workbook xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships"><sheets><sheet r:id="rId1"/></sheets></workbook>""")
                entry("xl/_rels/workbook.xml.rels", """<Relationships><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet" Target="worksheets/sheet1.xml"/></Relationships>""")
                val headers = listOf("الرقم", "الرقم (ع)", "الرتبة", "الاسم", "الشفت")
                val header = headers.mapIndexed { i, value -> """<c r="${'A' + i}1" t="inlineStr"><is><t>$value</t></is></c>""" }.joinToString("")
                entry("xl/worksheets/sheet1.xml", """<worksheet><sheetData><row r="1">$header</row><row r="2"><c r="B2" t="inlineStr"><is><t>0007&amp;8</t></is></c></row></sheetData></worksheet>""")
            }
            return output.toByteArray()
        }
        fun read(prefix: String) = com.altamam.app.util.ExcelHelper.readXlsxRows(java.io.ByteArrayInputStream(book(prefix)))
        check(read("<!-- <!DOCTYPE example> -->").single().second[1] == "0007&8")
        for (prefix in listOf("<!DOCTYPE workbook>", "<!DOCTYPE workbook [<!ENTITY demo 'synthetic'>]>", "<!DOCTYPE workbook SYSTEM 'urn:altamam:test'>")) {
            check(runCatching { read(prefix) }.exceptionOrNull() is com.altamam.app.util.ExcelReadException)
        }
    }

    /** Device filesystem acceptance: disposable directory, no production backups or credentials. */
    private fun exerciseBackupDirectoryDurability() {
        val folder = java.nio.file.Files.createTempDirectory(targetContext.noBackupFilesDir.toPath(), "backup-sync-test-").toFile()
        try {
            val pending = File(folder, "pending.tmp")
            val published = File(folder, "published.altamam")
            val bytes = ByteArray(100) { it.toByte() }
            java.io.FileOutputStream(pending).use { it.write(bytes); it.fd.sync() }
            java.nio.file.Files.move(pending.toPath(), published.toPath(), java.nio.file.StandardCopyOption.ATOMIC_MOVE)
            val digest = com.altamam.app.security.SecurityUtils.sha256Hex(bytes)
            check(com.altamam.app.data.local.checkDailyPublication(published, digest))
            check(!pending.exists() && published.readBytes().contentEquals(bytes))
        } finally { folder.deleteRecursively() }
    }

    /** Real Android corruption handling, on a disposable database only. */
    private fun exerciseCorruptionPreservation() {
        val name = "altamam-corruption-test-${UUID.randomUUID()}.db"
        val ctx = targetContext
        val file = ctx.getDatabasePath(name)
        try {
            AlTamamDbHelper(ctx, name).use { helper ->
                helper.writableDatabase.execSQL("INSERT INTO system_meta VALUES('corruption_test_marker','DEMO')")
            }
            // A non-SQLite header must never cause the helper to seed a new database.
            java.io.RandomAccessFile(file, "rw").use { it.write(ByteArray(16) { 0x7f.toByte() }) }
            val original = file.readBytes()
            repeat(2) {
                val failure = runCatching { AlTamamDbHelper(ctx, name).use { it.writableDatabase } }.exceptionOrNull()
                check(failure != null) { "Corrupt database unexpectedly opened" }
                check(file.exists() && original.contentEquals(file.readBytes())) { "Corrupt database was changed or replaced" }
            }
        } finally { ctx.deleteDatabase(name) }
    }

    /** Disposable synthetic report. Checks the real Android PDF renderer, not a host substitute. */
    private fun exerciseArabicPdf() {
        val file = File.createTempFile("DEMO-arabic-report-", ".pdf", targetContext.cacheDir)
        val dates = (0L..729L).map { LocalDate.of(2024, 1, 1).plusDays(it).toString() }
        val employee = Employee("DEMO-pdf", "DEMO-100", "جندي", "فرد تجريبي اسم رباعي", "DEMO-shift", "الأول", dates.first())
        val status = AttendanceStatus("DEMO-status", "present", "موجود", "م", "#1565C0")
        // Include built-in, custom, archived, and historically distinct colors in one real PDF.
        val extraStatuses = listOf(
            AttendanceStatus("DEMO-absent", "absent", "غياب", "غ", "#C62828"),
            AttendanceStatus("DEMO-leave", "leave", "إجازة", "ج", "#E69900"),
            AttendanceStatus("DEMO-permission", "permission", "إذن", "ن", "#2E7D32"),
            AttendanceStatus("DEMO-custom", "custom_demo", "حالة تجريبية", "خ", "#6A1B9A", isArchived = true),
            AttendanceStatus("DEMO-custom", "custom_demo", "حالة تاريخية", "خ", "#123456", isArchived = true),
            AttendanceStatus("DEMO-pending", "pending_confirm", "بانتظار التأكيد", "؟", "#000000", isSmartPending = true)
        )
        val separatedDates = dates.take(5).filterIndexed { index, _ -> index % 2 == 0 }
        val buckets = listOf(StatusReportBucket(status, separatedDates.size, separatedDates)) +
            extraStatuses.mapIndexed { index, extra ->
                StatusReportBucket(extra, 1, listOf(dates[dates.size - extraStatuses.size + index]))
            }
        val expectedColors = (listOf(status) + extraStatuses).map { android.graphics.Color.parseColor(it.colorHex) }.toSet()
        val report = EmployeePeriodReport(employee, dates.first(), dates.last(), dates.size, separatedDates.size + extraStatuses.size, 0, dates.size - separatedDates.size - extraStatuses.size, buckets)
        val small = report.copy(buckets = listOf(buckets.first()), recordedDays = separatedDates.size,
            missingEligibleDays = dates.size - separatedDates.size)
        val small2 = small.copy(employee = employee.copy(id = "DEMO-pdf-2", employeeCode = "DEMO-102"),
            buckets = listOf(buckets[1]), recordedDays = 1, missingEligibleDays = dates.size - 1)
        val large = report.copy(employee = employee.copy(id = "DEMO-pdf-3", employeeCode = "DEMO-103"),
            buckets = buckets.drop(2), recordedDays = buckets.drop(2).sumOf { it.totalDays },
            missingEligibleDays = dates.size - buckets.drop(2).sumOf { it.totalDays })
        val reports = listOf(small, small2, large)
        val oversized = report.copy(buckets = listOf(StatusReportBucket(status, 365, dates.filterIndexed { i, _ -> i % 2 == 0 })))
        val rejected = java.io.ByteArrayOutputStream()
        check(runCatching { PdfReportExporter.exportReportsToPdf(targetContext, rejected, listOf(oversized), "DEMO") {} }.isFailure)
        check(rejected.size() == 0) { "Oversized report published partial PDF" }
        try {
            file.outputStream().use { PdfReportExporter.exportReportsToPdf(targetContext, it, reports, "DEMO", checkAccess = {}) }
            // Revocation during native serialization must not report success.
            var allowed = true
            var writes = 0
            val revokedSink = object : java.io.OutputStream() {
                override fun write(value: Int) { writes++; allowed = false }
                override fun write(bytes: ByteArray, offset: Int, length: Int) {
                    check(length <= 65536)
                    writes++
                    allowed = false
                }
            }
            check(runCatching {
                PdfReportExporter.exportReportsToPdf(targetContext, revokedSink, reports, "DEMO") { check(allowed) }
            }.isFailure)
            check(writes == 1) { "PDF serialization continued after access was revoked" }
            check(file.length() > 1024)
            // PDF dictionary syntax is ASCII; embedded font streams have a FontFile entry.
            check(file.readBytes().toString(Charsets.ISO_8859_1).contains("/FontFile")) { "PDF has no embedded font marker" }
            val descriptor = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
            PdfRenderer(descriptor).use { renderer ->
                val seenColors = mutableSetOf<Int>()
                check(renderer.pageCount == 2) { "Expected two pages for three complete employee reports" }
                val colorsByPage = mutableListOf<Set<Int>>()
                for (i in 0 until renderer.pageCount) renderer.openPage(i).use { page ->
                    check(page.width > page.height) { "Expected landscape PDF" }
                    val bitmap = Bitmap.createBitmap(page.width, page.height, Bitmap.Config.ARGB_8888)
                    try {
                        bitmap.eraseColor(android.graphics.Color.WHITE)
                        page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                        val pixels = IntArray(bitmap.width * bitmap.height)
                        bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
                        check(pixels.any { it != android.graphics.Color.WHITE && (it ushr 24) != 0 }) { "Blank PDF page $i" }
                        // A solid status band must have a substantial interior of its configured RGB.
                        val pageColors = mutableSetOf<Int>()
                        for (expected in expectedColors) {
                            fun near(pixel: Int): Boolean = (pixel ushr 24) == 255 &&
                                listOf(16, 8, 0).all { shift ->
                                    kotlin.math.abs(((pixel ushr shift) and 255) - ((expected ushr shift) and 255)) <= 3
                                }
                            // Inspect a vertical strip safely inside the colored band and outside text.
                            val x = bitmap.width - 85
                            var run = 0
                            var longest = 0
                            for (y in 0 until bitmap.height) {
                                run = if (near(pixels[y * bitmap.width + x])) run + 1 else 0
                                longest = maxOf(longest, run)
                            }
                            if (longest >= 8) { seenColors.add(expected); pageColors.add(expected) }
                        }
                        colorsByPage.add(pageColors)
                    } finally { bitmap.recycle() }
                }
                check(colorsByPage[0] == setOf(status, extraStatuses.first()).map { android.graphics.Color.parseColor(it.colorHex) }.toSet())
                check(colorsByPage[1] == extraStatuses.drop(1).map { android.graphics.Color.parseColor(it.colorHex) }.toSet())
                check(seenColors == expectedColors) { "Missing PDF status color bands: ${expectedColors - seenColors}" }
            }
        } finally { file.delete() }
    }

    private fun count(db: SQLiteDatabase, sql: String): Int =
        db.rawQuery(sql, null).use { c -> check(c.moveToFirst()); c.getInt(0) }

    private fun exerciseFreshDatabase() {
        val name = "altamam-foundation-test-${UUID.randomUUID()}.db"
        val ctx = targetContext
        try {
            AlTamamDbHelper(ctx, name).use { helper ->
                val db = helper.writableDatabase
                check(db.version == 8)
                check(count(db, "SELECT COUNT(*) FROM statuses") == 5)
                check(count(db, "SELECT COUNT(*) FROM audit_logs WHERE transaction_id IS NULL") == 0)
                db.execSQL("INSERT INTO system_meta VALUES('foundation_test_marker','DEMO')")
                db.rawQuery("PRAGMA foreign_key_check", null).use { check(!it.moveToFirst()) }
            }
            AlTamamDbHelper(ctx, name).use { helper ->
                check(count(helper.readableDatabase, "SELECT COUNT(*) FROM system_meta WHERE meta_key='foundation_test_marker' AND meta_value='DEMO'") == 1)
            }
        } finally { ctx.deleteDatabase(name) }
    }

    private fun exerciseUpgrade() {
        val name = "altamam-foundation-upgrade-${UUID.randomUUID()}.db"
        val ctx = targetContext
        try {
            // V1 fixture from the original project schema, populated with disposable data only.
            val sql = context.assets.open("schema_v1.sql").bufferedReader().use { it.readText() }
            ctx.openOrCreateDatabase(name, 0, null).use { db ->
                db.setForeignKeyConstraintsEnabled(true)
                db.beginTransaction()
                try {
                    for (statement in sql.split(';')) if (statement.isNotBlank()) db.execSQL(statement.trim())
                    db.execSQL("INSERT INTO shifts(id,name,created_at,updated_at) VALUES('DEMO-shift','تجريبي','2026-01-01 00:00:00','2026-01-01 00:00:00')")
                    db.execSQL("INSERT INTO employees(id,employee_code,rank,full_name,shift_id,joined_date,created_at,updated_at) VALUES('DEMO-employee','DEMO-100','جندي','تجريبي اسم رباعي فرد','DEMO-shift','2026-01-01','2026-01-01 00:00:00','2026-01-01 00:00:00')")
                    db.execSQL("INSERT INTO employee_code_registry VALUES('DEMO-100','DEMO-employee','2026-01-01 00:00:00')")
                    db.execSQL("INSERT INTO employee_history(id,employee_id,effective_date,employee_code,full_name,rank,shift_id,changed_by_name,created_at) VALUES('DEMO-history','DEMO-employee','2026-01-01','DEMO-099','تجريبي اسم رباعي فرد','جندي','DEMO-shift','DEMO','2026-01-01 00:00:00')")
                    db.version = 1
                    db.setTransactionSuccessful()
                } finally { db.endTransaction() }
            }
            AlTamamDbHelper(ctx, name).use { helper ->
                val db = helper.writableDatabase
                check(db.version == 8)
                check(count(db, "SELECT COUNT(*) FROM employee_code_registry WHERE employee_id='DEMO-employee'") == 2)
                check(count(db, "SELECT COUNT(*) FROM employee_history WHERE id='DEMO-history' AND employee_code='DEMO-099'") == 1)
                var rejected = false
                try { db.execSQL("UPDATE employees SET joined_date='2026-02-30' WHERE id='DEMO-employee'") }
                catch (_: SQLiteConstraintException) { rejected = true }
                check(rejected)
                db.rawQuery("PRAGMA foreign_key_check", null).use { check(!it.moveToFirst()) }
            }
        } finally { ctx.deleteDatabase(name) }
    }
}
