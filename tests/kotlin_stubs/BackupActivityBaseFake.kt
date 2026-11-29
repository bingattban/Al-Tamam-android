package com.altamam.app.ui

import android.net.Uri
import androidx.appcompat.app.AppCompatActivity
import androidx.activity.result.contract.ActivityResultContract
import com.altamam.app.data.AlTamamRepositoryContract
import com.altamam.app.model.UserAccount
import java.io.InputStream
import java.io.OutputStream

// Compile-only boundary: the real repository contract is used, not a fake business API.
abstract class BaseAuthActivity : AppCompatActivity() {
    protected val activeUser: UserAccount? get() = null
    protected val repo: AlTamamRepositoryContract get() = error("Compile-only stub")
    protected open fun screenAccessError(user: UserAccount): String? = null
    protected fun verifySessionOrRedirect(): Boolean = true
    protected fun redirectAfterPasswordChange() {}
    protected fun showMessage(title: String, message: String, positive: String = "إغلاق", negative: String? = null, onCancel: () -> Unit = {}, onConfirm: () -> Unit = {}) {}
    @androidx.compose.runtime.Composable protected fun MessageDialogs() {}
    internal fun <T> runAuthorizedTask(task: () -> T, onResult: (Result<T>) -> Unit) {}
    fun runOnUiThread(action: () -> Unit) {}
    val contentResolver = ContentResolverFake()
    fun <I, O> registerForActivityResult(contract: ActivityResultContract<I, O>, callback: (O) -> Unit): Launcher<I> = Launcher()
}
class Launcher<I> { fun launch(input: I) {} }
class ContentResolverFake {
    fun openInputStream(uri: Uri): InputStream? = null
    fun openOutputStream(uri: Uri, mode: String): OutputStream? = null
}
