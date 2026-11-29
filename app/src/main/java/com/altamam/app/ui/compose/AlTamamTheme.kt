package com.altamam.app.ui.compose

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.graphics.toArgb
import androidx.core.view.WindowCompat
import android.app.Activity
import android.content.ContextWrapper
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import com.altamam.app.R
import com.altamam.app.model.AppSettings
import com.altamam.app.util.QuickAttendanceParser

/** Live observable theme preferences synchronized across all Compose screens. */
internal object AlTamamThemeState {
    const val THEME_SYSTEM = "SYSTEM"
    const val THEME_LIGHT = "LIGHT"
    const val THEME_DARK = "DARK"

    var themeMode by mutableStateOf(THEME_SYSTEM)

    fun sync(settings: AppSettings) {
        themeMode = settings.themeMode
    }
}

@Immutable
internal data class AlTamamExtendedColors(
    val headerBg: Color,
    val headerContent: Color,
    val headerSubtle: Color,
    val cardBorder: Color,
    val tableStripe: Color,
    val success: Color,
    val successContainer: Color,
    val warning: Color,
    val warningContainer: Color,
    val danger: Color,
    val dangerContainer: Color,
    val info: Color,
    val infoContainer: Color,
    val isDark: Boolean
)

private val LightExtendedColors = AlTamamExtendedColors(
    headerBg = Color(0xFFDCEFFB),
    headerContent = Color(0xFF12374F),
    headerSubtle = Color(0xFF4E6173),
    cardBorder = Color(0xFFDDE5ED),
    tableStripe = Color(0xFFF5F7FB),
    success = Color(0xFF1B7A43),
    successContainer = Color(0xFFDCF5E6),
    warning = Color(0xFFB45309),
    warningContainer = Color(0xFFFEF3C7),
    danger = Color(0xFFC62828),
    dangerContainer = Color(0xFFFDE8E8),
    info = Color(0xFF1565C0),
    infoContainer = Color(0xFFDBEAFE),
    isDark = false
)

private val DarkExtendedColors = AlTamamExtendedColors(
    headerBg = Color(0xFF234966),
    headerContent = Color(0xFFD5ECFB),
    headerSubtle = Color(0xFFB9CAD9),
    cardBorder = Color(0xFF33485D),
    tableStripe = Color(0xFF203249),
    success = Color(0xFF4ADE80),
    successContainer = Color(0xFF133624),
    warning = Color(0xFFFBBF24),
    warningContainer = Color(0xFF3A280C),
    danger = Color(0xFFF87171),
    dangerContainer = Color(0xFF3B181B),
    info = Color(0xFF60A5FA),
    infoContainer = Color(0xFF142B47),
    isDark = true
)

internal val LocalAlTamamColors = staticCompositionLocalOf { LightExtendedColors }

private val lightPalette = lightColorScheme(
    primary = Color(0xFF195B82), onPrimary = Color.White,
    primaryContainer = Color(0xFFDCEFFB), onPrimaryContainer = Color(0xFF12374F),
    secondary = Color(0xFF087E71), onSecondary = Color.White,
    secondaryContainer = Color(0xFFD7F4EA), onSecondaryContainer = Color(0xFF124D46),
    tertiary = Color(0xFF916322), onTertiary = Color.White,
    tertiaryContainer = Color(0xFFFFEDD2), onTertiaryContainer = Color(0xFF674312),
    background = Color(0xFFF5F7FB), onBackground = Color(0xFF192B3D),
    surface = Color.White, onSurface = Color(0xFF192B3D),
    surfaceVariant = Color(0xFFEAF0F6), onSurfaceVariant = Color(0xFF4E6173),
    surfaceTint = Color(0xFF195B82),
    surfaceContainerLowest = Color.White, surfaceContainerLow = Color.White,
    surfaceContainer = Color(0xFFF0F4F8), surfaceContainerHigh = Color(0xFFEAF0F6),
    surfaceContainerHighest = Color(0xFFDDE5ED),
    inverseSurface = Color(0xFF192B3D), inverseOnSurface = Color(0xFFF5F7FB),
    inversePrimary = Color(0xFFA7D7F9),
    outline = Color(0xFF708497), outlineVariant = Color(0xFFDDE5ED),
    error = Color(0xFFC62828), onError = Color.White,
    errorContainer = Color(0xFFFDE8E8), onErrorContainer = Color(0xFF7F1D1D)
)

private val darkPalette = darkColorScheme(
    primary = Color(0xFFA7D7F9), onPrimary = Color(0xFF08324A),
    primaryContainer = Color(0xFF234966), onPrimaryContainer = Color(0xFFD5ECFB),
    secondary = Color(0xFF8EDCCB), onSecondary = Color(0xFF083B34),
    secondaryContainer = Color(0xFF1D524A), onSecondaryContainer = Color(0xFFC8EEE6),
    tertiary = Color(0xFFEBC58A), onTertiary = Color(0xFF51370D),
    tertiaryContainer = Color(0xFF624821), onTertiaryContainer = Color(0xFFFDE7C8),
    background = Color(0xFF0F1927), onBackground = Color(0xFFE7EFF8),
    surface = Color(0xFF182638), onSurface = Color(0xFFE7EFF8),
    surfaceVariant = Color(0xFF26384C), onSurfaceVariant = Color(0xFFB9CAD9),
    surfaceTint = Color(0xFFA7D7F9),
    surfaceContainerLowest = Color(0xFF0F1927), surfaceContainerLow = Color(0xFF192A3D),
    surfaceContainer = Color(0xFF203249), surfaceContainerHigh = Color(0xFF2A3F55),
    surfaceContainerHighest = Color(0xFF33485D),
    inverseSurface = Color(0xFFE7EFF8), inverseOnSurface = Color(0xFF192B3D),
    inversePrimary = Color(0xFF195B82),
    outline = Color(0xFF8196A9), outlineVariant = Color(0xFF33485D),
    error = Color(0xFFF87171), onError = Color(0xFF450A0A),
    errorContainer = Color(0xFF3B181B), onErrorContainer = Color(0xFFFECACA)
)

@Composable
internal fun AlTamamTheme(
    themeMode: String = AlTamamThemeState.themeMode,
    content: @Composable () -> Unit
) {
    val darkTheme = when (themeMode) {
        AlTamamThemeState.THEME_DARK -> true
        AlTamamThemeState.THEME_LIGHT -> false
        else -> isSystemInDarkTheme()
    }
    val cairo = remember {
        FontFamily(
            Font(R.font.cairo_regular),
            Font(R.font.cairo_medium, FontWeight.Medium),
            Font(R.font.cairo_semibold, FontWeight.SemiBold),
            Font(R.font.cairo_bold, FontWeight.Bold)
        )
    }
    val tajawal = remember {
        FontFamily(
            Font(R.font.tajawal_regular),
            Font(R.font.tajawal_medium, FontWeight.Medium),
            Font(R.font.tajawal_bold, FontWeight.Bold)
        )
    }
    val heading = cairo
    val body = tajawal
    val typography = remember(heading, body) {
        val base = Typography()
        Typography(
            displayLarge = base.displayLarge.copy(fontFamily = heading),
            displayMedium = base.displayMedium.copy(fontFamily = heading),
            displaySmall = base.displaySmall.copy(fontFamily = heading),
            headlineLarge = base.headlineLarge.copy(fontFamily = heading, fontWeight = FontWeight.Bold),
            headlineMedium = base.headlineMedium.copy(fontFamily = heading, fontWeight = FontWeight.Bold),
            headlineSmall = base.headlineSmall.copy(fontFamily = heading, fontWeight = FontWeight.Bold),
            titleLarge = base.titleLarge.copy(fontFamily = heading, fontWeight = FontWeight.Bold),
            titleMedium = base.titleMedium.copy(fontFamily = heading, fontWeight = FontWeight.SemiBold),
            titleSmall = base.titleSmall.copy(fontFamily = heading, fontWeight = FontWeight.SemiBold),
            bodyLarge = base.bodyLarge.copy(fontFamily = body),
            bodyMedium = base.bodyMedium.copy(fontFamily = body),
            bodySmall = base.bodySmall.copy(fontFamily = body),
            labelLarge = base.labelLarge.copy(fontFamily = heading, fontWeight = FontWeight.SemiBold),
            labelMedium = base.labelMedium.copy(fontFamily = body, fontWeight = FontWeight.Medium),
            labelSmall = base.labelSmall.copy(fontFamily = body)
        )
    }
    val extended = if (darkTheme) DarkExtendedColors else LightExtendedColors
    val palette = if (darkTheme) darkPalette else lightPalette
    val view = LocalView.current
    SideEffect {
        // System status area follows the page background, without an application toolbar.
        var ctx = view.context
        while (ctx is ContextWrapper && ctx !is Activity) ctx = ctx.baseContext
        val activity = ctx as? Activity
        if (activity != null && !view.isInEditMode) {
            val window = activity.window
            val controller = WindowCompat.getInsetsController(window, window.decorView)
            controller.isAppearanceLightStatusBars = !darkTheme
            controller.isAppearanceLightNavigationBars = !darkTheme
            window.statusBarColor = palette.background.toArgb()
            window.navigationBarColor = palette.surface.toArgb()
            window.decorView.setBackgroundColor(palette.background.toArgb())
        }
    }
    CompositionLocalProvider(
        LocalLayoutDirection provides LayoutDirection.Rtl,
        LocalContentColor provides palette.onBackground,
        LocalAlTamamColors provides extended
    ) {
        MaterialTheme(
            colorScheme = if (darkTheme) darkPalette else lightPalette,
            typography = typography,
            shapes = Shapes(
                extraSmall = RoundedCornerShape(TamamDesignTokens.radiusExtraSmall),
                small = RoundedCornerShape(TamamDesignTokens.radiusSmall),
                medium = RoundedCornerShape(TamamDesignTokens.radiusMedium),
                large = RoundedCornerShape(TamamDesignTokens.radiusLarge),
                extraLarge = RoundedCornerShape(TamamDesignTokens.radiusExtraLarge)
            ),
            content = content
        )
    }
}

@Composable
internal fun TamamPage(content: @Composable ColumnScope.() -> Unit) {
    Column(
        Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = TamamDesignTokens.pageHorizontal, vertical = TamamDesignTokens.pageVertical),
        verticalArrangement = Arrangement.spacedBy(TamamDesignTokens.pageGap),
        content = content
    )
}

@Composable
internal fun TamamHeading(title: String, subtitle: String) {
    Row(
        Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(TamamDesignTokens.sectionGap)
    ) {
        Box(
            Modifier.width(TamamDesignTokens.headingAccentWidth)
                .height(TamamDesignTokens.headingAccentHeight)
                .background(MaterialTheme.colorScheme.primary, RoundedCornerShape(TamamDesignTokens.radiusExtraSmall))
        )
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(TamamDesignTokens.headingGap)) {
            Text(title, style = MaterialTheme.typography.headlineSmall,
                color = MaterialTheme.colorScheme.onBackground, modifier = Modifier.semantics { heading() })
            if (subtitle.isNotBlank()) {
                Text(subtitle, style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
internal fun TamamCard(
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit
) {
    val ext = LocalAlTamamColors.current
    OutlinedCard(
        modifier = modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        border = BorderStroke(TamamDesignTokens.borderWidth, ext.cardBorder),
        colors = CardDefaults.outlinedCardColors(containerColor = MaterialTheme.colorScheme.surface)
    ) {
        Column(
            Modifier.padding(TamamDesignTokens.cardPadding),
            verticalArrangement = Arrangement.spacedBy(TamamDesignTokens.cardGap),
            content = content
        )
    }
}

@Composable
internal fun <T> TamamSelect(
    label: String,
    options: List<T>,
    selected: T,
    labelOf: (T) -> String,
    enabled: Boolean = true,
    onSelect: (T) -> Unit
) {
    var expanded by remember { mutableStateOf(false) }
    var searchQuery by remember { mutableStateOf("") }
    val large = options.size > 12
    val selectionLabel = if (selected in options) labelOf(selected) else "اختر من القائمة"
    val ext = LocalAlTamamColors.current
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(label, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurface)
        Box {
            OutlinedButton(
                onClick = { if (enabled && options.isNotEmpty()) { searchQuery = ""; expanded = true } },
                enabled = enabled && options.isNotEmpty(),
                shape = MaterialTheme.shapes.small,
                border = BorderStroke(1.dp, ext.cardBorder),
                colors = ButtonDefaults.outlinedButtonColors(
                    containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
                    contentColor = MaterialTheme.colorScheme.onSurface
                ),
                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 12.dp),
                modifier = Modifier.fillMaxWidth().heightIn(min = TamamDesignTokens.actionMinHeight)
            ) {
                Text(
                    selectionLabel,
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.bodyMedium
                )
                Icon(
                    painter = painterResource(R.drawable.ic_tamam_chevron_down),
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            if (!large && enabled) DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                options.forEach { option ->
                    val isSelected = option == selected
                    DropdownMenuItem(
                        modifier = Modifier.semantics { this.selected = isSelected },
                        text = {
                            Text(
                                labelOf(option),
                                fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal,
                                color = if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface
                            )
                        },
                        trailingIcon = if (isSelected) {
                            {
                                Icon(
                                    painter = painterResource(R.drawable.ic_tamam_check),
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp),
                                    tint = MaterialTheme.colorScheme.primary
                                )
                            }
                        } else null,
                        onClick = { expanded = false; onSelect(option) }
                    )
                }
            }
        }
    }
    if (expanded && large && enabled) {
        val query = QuickAttendanceParser.normalize(searchQuery).lowercase()
        val indexed = remember(options, labelOf) { options.map { it to QuickAttendanceParser.normalize(labelOf(it)).lowercase() } }
        val filtered = remember(indexed, query) { indexed.filter { it.second.contains(query) }.map { it.first } }
        AlertDialog(
            onDismissRequest = { expanded = false },
            properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
            shape = MaterialTheme.shapes.large,
            title = { Text(label, style = MaterialTheme.typography.titleLarge, modifier = Modifier.semantics { heading() }) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        searchQuery,
                        { searchQuery = it },
                        label = { Text("بحث") },
                        leadingIcon = {
                            Icon(painterResource(R.drawable.ic_tamam_search), contentDescription = null, modifier = Modifier.size(18.dp))
                        },
                        shape = MaterialTheme.shapes.small,
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Text("${filtered.size} خيار", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (filtered.isEmpty()) {
                        Text("لا توجد نتائج مطابقة", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    } else {
                        LazyColumn(Modifier.fillMaxWidth().heightIn(max = 300.dp)) {
                            items(filtered) { option ->
                                Row(
                                    Modifier
                                        .fillMaxWidth()
                                        .selectable(selected = option == selected, role = Role.RadioButton, onClick = { expanded = false; onSelect(option) })
                                        .heightIn(min = TamamDesignTokens.actionMinHeight)
                                        .padding(vertical = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    RadioButton(selected = option == selected, onClick = null)
                                    Spacer(Modifier.width(8.dp))
                                    Text(labelOf(option), modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { expanded = false }, modifier = Modifier.heightIn(min = TamamDesignTokens.actionMinHeight)) { Text("إغلاق") } }
        )
    }
    LaunchedEffect(enabled, options.isEmpty()) { if (!enabled || options.isEmpty()) expanded = false }
}

/** Page layout without an application toolbar. Android back navigation remains available. */
@Composable
internal fun TamamScreen(
    title: String,
    subtitle: String,
    content: @Composable ColumnScope.() -> Unit
) {
    Column(
        Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)
            .statusBarsPadding().navigationBarsPadding().imePadding()
            .padding(horizontal = TamamDesignTokens.screenHorizontal, vertical = TamamDesignTokens.screenVertical),
        verticalArrangement = Arrangement.spacedBy(TamamDesignTokens.screenGap)
    ) {
        TamamHeading(title, subtitle)
        content()
    }
}
