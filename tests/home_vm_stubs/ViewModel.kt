package androidx.lifecycle

/** Host-only stand-in; Android lifecycle integration must be tested on device. */
open class ViewModel {
    protected open fun onCleared() {}
}
