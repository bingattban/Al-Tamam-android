package androidx.appcompat.app
import android.content.Context
import android.content.Intent
import android.content.Resources
import android.view.View
import android.os.Bundle
open class AppCompatActivity: Context() {
    var isFinishing = false
    var isDestroyed = false
    val window = Window()
    val resources = Resources()
    val layoutInflater: Any = Any()
    open fun onCreate(savedInstanceState: Bundle?) {}
    open fun onResume() {}
    open fun onPause() {}
    open fun onDestroy() {}
    open fun onUserInteraction() {}
    fun setContentView(view: View) {}
    fun startActivity(intent: Intent) {}
    fun finish() { isFinishing=true }
}
class Window { val decorView = View(); fun addFlags(flags: Int) {} ; fun setSoftInputMode(mode: Int) {} }
class AlertDialog {
    val window: Window? = Window()
    fun setOnDismissListener(listener: (Any?) -> Unit) {}
    fun setCancelable(value: Boolean) {}
    fun setCanceledOnTouchOutside(value: Boolean) {}
    fun setOnShowListener(listener: ()->Unit) {}
    fun getButton(which: Int): android.widget.TextView = android.widget.TextView(Context())
    fun show() {}
    fun dismiss() {}
}
