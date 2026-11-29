package androidx.compose.runtime
import kotlin.reflect.KProperty
@Target(AnnotationTarget.FUNCTION, AnnotationTarget.TYPE)
annotation class Composable
class MutableState<T>(var value: T)
fun <T> mutableStateOf(value: T): MutableState<T> = MutableState(value)
operator fun <T> MutableState<T>.getValue(receiver: Any?, property: KProperty<*>): T = value
operator fun <T> MutableState<T>.setValue(receiver: Any?, property: KProperty<*>, value: T) { this.value = value }
@Composable fun <T> remember(vararg keys: Any?, calculation: () -> T): T = calculation()
@Composable fun <T> key(vararg keys: Any?, block: @Composable () -> T): T = block()
@Composable fun <T> kotlinx.coroutines.flow.StateFlow<T>.collectAsState(): MutableState<T> = MutableState(value)
