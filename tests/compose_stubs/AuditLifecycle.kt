package androidx.lifecycle

/** Compile-only stand-in for Android's ViewModelProvider. */
class ViewModelProvider(owner: Any) {
    operator fun <T : ViewModel> get(modelClass: Class<T>): T = error("Compile-only stub")
}
