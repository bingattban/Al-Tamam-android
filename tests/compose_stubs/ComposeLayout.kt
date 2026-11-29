package androidx.compose.foundation.layout
import androidx.compose.ui.Modifier
import androidx.compose.runtime.Composable
object Arrangement { fun spacedBy(value: Int): Any = Unit }
interface ColumnScope { fun Modifier.weight(value: Float): Modifier = this }
fun Modifier.fillMaxWidth(): Modifier = this
fun Modifier.heightIn(min: Int = 0, max: Int = Int.MAX_VALUE): Modifier = this
@Composable fun Column(modifier: Modifier = Modifier, verticalArrangement: Any = Unit, content: @Composable ColumnScope.() -> Unit) {}

fun Modifier.width(value: Int): Modifier = this
@Composable fun Box(modifier: Modifier = Modifier, content: @Composable () -> Unit) {}
