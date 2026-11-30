package android.view
open class View {
    var layoutDirection: Int = 0
    var visibility: Int = 0
    var isEnabled: Boolean = true
    var isSaveEnabled: Boolean = true
    var layoutParams: ViewGroup.LayoutParams = ViewGroup.LayoutParams(0,0)
    fun setBackgroundColor(color: Int) {}
    fun post(block: () -> Unit) { block() }
    fun postDelayed(action: Runnable, delayMillis: Long): Boolean = true
    fun removeCallbacks(action: Runnable): Boolean = true
    companion object { const val LAYOUT_DIRECTION_RTL=1; const val VISIBLE=0; const val GONE=8 }
}

open class ViewGroup : View() {
    open class LayoutParams(var width: Int, var height: Int) {
        companion object { const val MATCH_PARENT=-1; const val WRAP_CONTENT=-2 }
    }
}

class WindowManager { class LayoutParams { companion object { const val FLAG_SECURE=8192; const val SOFT_INPUT_ADJUST_RESIZE=16 } } }

object Gravity { const val CENTER_VERTICAL = 16 }
