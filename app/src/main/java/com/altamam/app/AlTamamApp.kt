package com.altamam.app

import android.app.Application
import android.content.pm.ApplicationInfo
import android.util.Log
import com.altamam.app.data.*
import com.altamam.app.data.local.AlTamamDbHelper
import com.altamam.app.security.SessionManager
import com.altamam.app.ui.compose.AlTamamThemeState
import com.altamam.app.ui.state.TabStateStore
import com.altamam.app.ui.state.LoginCoordinator
import com.altamam.app.util.AppExecutors
import com.altamam.app.util.AppDiagnostics
import com.altamam.app.util.FieldDiagnostics
import com.altamam.app.util.AppDiagnostics.Event
import com.altamam.app.util.GuardedFileTransfer
import com.altamam.app.util.RolloverScheduler
import com.altamam.app.util.DailyBackupJob
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class AlTamamApp : Application() {

    private lateinit var dbHelper: AlTamamDbHelper
    private val rolloverExecutor = Executors.newSingleThreadExecutor()
    private val rolloverQueued = AtomicBoolean(false)
    private val rolloverRequested = AtomicBoolean(false)
    private val maintenanceLock = Any()

    val executors: AppExecutors = AppExecutors()
    val tabStateStore: TabStateStore = TabStateStore()

    lateinit var sessionManager: SessionManager
        private set

    private lateinit var localRepository: AlTamamRepository
    val repository: AlTamamRepositoryContract get() = localRepository

    // Narrow domain gateways (Interface Segregation / Strangler Migration boundary).
    val authGateway: AuthSessionGateway get() = localRepository
    internal val loginCoordinator by lazy {
        LoginCoordinator(authGateway) { owner ->
            synchronized(sessionManager) {
                sessionManager.binding()?.owner == owner && !sessionManager.isTimedOut()
            }
        }
    }
    val userGateway: UserManagementGateway get() = localRepository
    val personnelGateway: PersonnelGateway get() = localRepository
    val attendanceGateway: AttendanceGateway get() = localRepository
    val rosterGateway: RosterAnalyticsGateway get() = localRepository
    val catalogGateway: CatalogImportGateway get() = localRepository
    val governanceGateway: GovernanceBackupGateway get() = localRepository

    override fun onCreate() {
        super.onCreate()
        FieldDiagnostics.initialize(this)
        AppDiagnostics.configure(applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0) { failed, message ->
            if (failed) Log.e(AppDiagnostics.TAG, message) else Log.i(AppDiagnostics.TAG, message)
            FieldDiagnostics.record(failed, message)
        }
        AppDiagnostics.event(Event.APP_START)
        try {
            instance = this
            dbHelper = AlTamamDbHelper(this)
            sessionManager = SessionManager(this)
            AlTamamThemeState.sync(sessionManager.getSettings())
            localRepository = AlTamamRepository(this, dbHelper, sessionManager)
            RolloverScheduler.scheduleMidnightRollover(this)
            DailyBackupJob.ensureScheduled(this)
            rolloverExecutor.execute {
                try {
                    GuardedFileTransfer.cleanupStale(cacheDir)
                } catch (failure: Exception) {
                    AppDiagnostics.failure(Event.CACHE_CLEANUP_FAILED, failure)
                }
                try {
                    GuardedFileTransfer.cleanupStaleCamera(cacheDir)
                } catch (failure: Exception) {
                    AppDiagnostics.failure(Event.CACHE_CLEANUP_FAILED, failure)
                }
            }
            requestRolloverCatchUp() // startup recovery: independent of login and best-effort alarm timing
            AppDiagnostics.event(Event.APP_READY)
        } catch (failure: Exception) {
            AppDiagnostics.failure(Event.APP_START_FAILED, failure)
            throw failure
        }
    }

    /** Safe background catch-up on process launch, activity resume and the internal daily alarm.
     * Only the trusted current-day maintenance entry is invoked; the UI gets no DB handle.
     */
    internal fun runDailyMaintenance() = synchronized(maintenanceLock) {
        AppDiagnostics.event(Event.MAINTENANCE_START)
        try {
            localRepository.runTrustedScheduledRollover()
            AppDiagnostics.event(Event.ROLLOVER_COMPLETE)
            localRepository.runTrustedDailyBackup()
            AppDiagnostics.event(Event.BACKUP_CHECK_COMPLETE)
        } catch (failure: Exception) {
            AppDiagnostics.failure(Event.MAINTENANCE_FAILED, failure)
            throw failure
        }
    }

    fun requestRolloverCatchUp() {
        rolloverRequested.set(true)
        if (!rolloverQueued.compareAndSet(false, true)) return
        try {
            rolloverExecutor.execute {
                try {
                    while (rolloverRequested.getAndSet(false)) runDailyMaintenance()
                } catch (_: Exception) {
                    // A later launch/resume or the next alarm retries the atomic transaction.
                } finally {
                    rolloverQueued.set(false)
                    if (rolloverRequested.get()) requestRolloverCatchUp()
                }
            }
        } catch (failure: RuntimeException) {
            AppDiagnostics.failure(Event.MAINTENANCE_QUEUE_FAILED, failure)
            rolloverQueued.set(false)
        }
    }

    companion object {
        @Volatile
        lateinit var instance: AlTamamApp
            private set
    }
}
