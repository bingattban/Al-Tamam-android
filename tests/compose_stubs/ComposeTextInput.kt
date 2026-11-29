package androidx.compose.ui.text.input
enum class KeyboardType { Text, Password }
interface VisualTransformation { companion object { val None = object : VisualTransformation {} } }
class PasswordVisualTransformation : VisualTransformation
