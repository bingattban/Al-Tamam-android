package android.content
class Intent(context: Context, target: Class<*>) {
    var flags: Int=0
    companion object { const val FLAG_ACTIVITY_NEW_TASK=0x10000000; const val FLAG_ACTIVITY_CLEAR_TASK=0x00008000 }
}
class Resources { val displayMetrics=DisplayMetrics() }
class DisplayMetrics { val density=1f }
interface DialogInterface { companion object { const val BUTTON_POSITIVE = -1 } }
