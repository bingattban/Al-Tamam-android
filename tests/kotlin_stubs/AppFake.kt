package com.altamam.app
import android.content.Context
import com.altamam.app.data.AlTamamRepository
import com.altamam.app.data.AlTamamRepositoryContract
import com.altamam.app.data.local.AlTamamDbHelper
import com.altamam.app.security.SessionManager
class AlTamamApp: Context() {
    val sessionManager = SessionManager(this)
    val repository: AlTamamRepositoryContract = AlTamamRepository(this,AlTamamDbHelper(this),sessionManager)
    fun requestRolloverCatchUp() {}
    companion object { val instance = AlTamamApp() }
}
