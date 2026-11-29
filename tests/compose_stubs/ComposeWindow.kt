package androidx.compose.ui.window
enum class SecureFlagPolicy { Inherit, SecureOn, SecureOff }
class DialogProperties(val securePolicy: SecureFlagPolicy = SecureFlagPolicy.Inherit)
