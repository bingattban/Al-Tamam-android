package androidx.activity.result.contract

import android.net.Uri

// Test-only signatures for the document picker. These never run in the app.
abstract class ActivityResultContract<I, O>
object ActivityResultContracts {
    class CreateDocument(mimeType: String) : ActivityResultContract<String, Uri?>()
    class OpenDocument : ActivityResultContract<Array<String>, Uri?>()
}
