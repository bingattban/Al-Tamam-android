package androidx.compose.ui.platform
import android.content.Context
import android.view.View
import androidx.compose.runtime.Composable
class ComposeView(context: Context) : View() {
    fun setContent(content: @Composable () -> Unit) {}
    fun setViewCompositionStrategy(strategy: ViewCompositionStrategy) {}
}
sealed class ViewCompositionStrategy { object DisposeOnViewTreeLifecycleDestroyed: ViewCompositionStrategy() }
