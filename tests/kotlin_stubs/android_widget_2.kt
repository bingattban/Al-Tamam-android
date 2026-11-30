package android.widget
import android.content.Context
import android.view.View
open class TextView(context: Context): View() {
    var text: CharSequence = ""
    var textSize: Float = 0f
    var typeface: Any? = null
    fun setTextColor(value: Int) {}
    fun setTypeface(face: Any?, style: Int) {}
    fun setPadding(left:Int, top:Int, right:Int, bottom:Int) {}
    fun setOnClickListener(listener: (View)->Unit) {}
}
open class EditText(context: Context): TextView(context) {
    var minLines: Int=0
    var maxLines: Int=0
    var hint: String=""
    var inputType: Int=0
    fun requestFocus() {}
    fun addTextChangedListener(watcher: android.text.TextWatcher) {}
    fun setSingleLine(value: Boolean) {}
    fun setText(value: String) { text=value }
}
open class LinearLayout(context: Context): android.view.ViewGroup() {
    var orientation: Int=0
    var gravity: Int=0
    fun addView(view: View) {}
    fun addView(view: View, params: android.view.ViewGroup.LayoutParams) {}
    fun removeAllViews() {}
    fun setPadding(left:Int, top:Int, right:Int, bottom:Int) {}
    class LayoutParams(w: Int, h: Int, weight: Float = 0f): android.view.ViewGroup.LayoutParams(w,h) {
        var marginEnd: Int=0
        var marginStart: Int=0
    }
    companion object { const val VERTICAL=1; const val HORIZONTAL=0 }
}

class ScrollView(ctx: Context) : android.view.ViewGroup() {
    fun addView(view: View) {}
}
class ArrayAdapter<T>(ctx: Context, layout: Int, list: List<T>)
open class AdapterView<T>: android.view.View() {
    interface OnItemSelectedListener {
        fun onItemSelected(parent: AdapterView<*>?, view: View?, pos: Int, id: Long)
        fun onNothingSelected(parent: AdapterView<*>?)
    }
}
class Spinner(ctx: Context): AdapterView<ArrayAdapter<*>>() {
    var adapter: ArrayAdapter<*>? = null
    var selectedItemPosition: Int = 0
    var onItemSelectedListener: AdapterView.OnItemSelectedListener? = null
    fun setSelection(index: Int) { selectedItemPosition = index }
}

class HorizontalScrollView(ctx: Context) : android.view.ViewGroup() { fun addView(view: View) {} }
class CheckBox(ctx: Context): TextView(ctx) { var isChecked = false; fun setOnCheckedChangeListener(listener: (CheckBox, Boolean) -> Unit) {} }
