package androidx.compose.material3
import androidx.compose.ui.Modifier
import androidx.compose.runtime.Composable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.window.DialogProperties
object MaterialTheme { val typography = Typography(); val colorScheme = Colors(); val shapes = Shapes() }
class Typography { val titleMedium: Any = Unit; val titleSmall: Any = Unit; val bodySmall: Any = Unit; val bodyMedium: Any = Unit }
class Colors { val error: Any = Unit; val onSurfaceVariant: Any = Unit }
class Shapes { val large: Any = Unit }
@Composable fun Text(text: String, style: Any? = null, color: Any? = null) {}
@Composable fun Button(onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true, content: @Composable () -> Unit) {}
@Composable fun OutlinedButton(onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true, content: @Composable () -> Unit) {}
@Composable fun TextButton(onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true, content: @Composable () -> Unit) {}
@Composable fun OutlinedTextField(value: String, onValueChange: (String) -> Unit, modifier: Modifier = Modifier, label: (@Composable () -> Unit)? = null, singleLine: Boolean = false, visualTransformation: VisualTransformation = VisualTransformation.None, keyboardOptions: KeyboardOptions = KeyboardOptions(), enabled: Boolean = true) {}
@Composable fun AlertDialog(onDismissRequest: () -> Unit, confirmButton: @Composable () -> Unit, properties: DialogProperties = DialogProperties(), title: (@Composable () -> Unit)? = null, text: (@Composable () -> Unit)? = null, dismissButton: (@Composable () -> Unit)? = null, shape: Any? = null) {}
@Composable fun LinearProgressIndicator(modifier: Modifier = Modifier) {}
