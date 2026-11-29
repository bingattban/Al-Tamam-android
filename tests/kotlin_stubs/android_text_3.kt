package android.text
object InputType { const val TYPE_CLASS_TEXT=1; const val TYPE_TEXT_VARIATION_PASSWORD=128 }

interface Editable : CharSequence
interface TextWatcher {
    fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int)
    fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int)
    fun afterTextChanged(s: Editable?)
}
