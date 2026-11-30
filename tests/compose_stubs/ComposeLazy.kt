package androidx.compose.foundation.lazy
import androidx.compose.ui.Modifier
import androidx.compose.runtime.Composable
interface LazyListScope { fun item(content: @Composable () -> Unit) }
fun LazyListScope.items(items: List<Any>, content: @Composable (Any) -> Unit) {}
fun LazyListScope.itemsIndexed(items: List<Any>, content: @Composable (Int, Any) -> Unit) {}
@Composable fun LazyColumn(modifier: Modifier, verticalArrangement: Any, content: LazyListScope.() -> Unit) {}
