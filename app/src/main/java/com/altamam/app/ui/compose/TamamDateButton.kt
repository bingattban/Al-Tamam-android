package com.altamam.app.ui.compose

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import com.altamam.app.R
import com.altamam.app.util.DateUtils
import java.time.Instant
import java.time.ZoneOffset

/** Material date selection represents calendar dates at UTC midnight, not device-local instants. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun TamamDateButton(
    initialIso: String,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    onSelected: (String) -> Unit,
    content: @Composable androidx.compose.foundation.layout.RowScope.() -> Unit
) {
    var open by remember { mutableStateOf(false) }
    val ext = LocalAlTamamColors.current
    OutlinedButton(
        onClick = { if (enabled) open = true },
        modifier = modifier.heightIn(min = TamamDesignTokens.actionMinHeight),
        enabled = enabled,
        shape = MaterialTheme.shapes.small,
        border = BorderStroke(TamamDesignTokens.borderWidth, ext.cardBorder),
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp)
    ) {
        Icon(
            painter = painterResource(R.drawable.ic_tamam_date),
            contentDescription = null,
            modifier = Modifier.size(16.dp),
            tint = MaterialTheme.colorScheme.primary
        )
        Spacer(Modifier.width(6.dp))
        content()
    }
    LaunchedEffect(enabled) { if (!enabled) open = false }
    if (open && enabled) {
        val initial = runCatching { DateUtils.parseDate(initialIso) }.getOrElse { DateUtils.today() }
        val configuration = LocalConfiguration.current
        val compact = configuration.screenHeightDp < 480 || configuration.screenWidthDp < 360 || LocalDensity.current.fontScale >= TamamDesignTokens.largeFontScale
        val state = rememberDatePickerState(
            initialSelectedDateMillis = initial.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli(),
            yearRange = minOf(1900, initial.year)..maxOf(2100, initial.year),
            initialDisplayMode = if (compact) DisplayMode.Input else DisplayMode.Picker
        )
        DatePickerDialog(
            onDismissRequest = { open = false },
            properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
            confirmButton = {
                TextButton(enabled = state.selectedDateMillis != null, modifier = Modifier.heightIn(min = TamamDesignTokens.actionMinHeight), onClick = {
                    val millis = state.selectedDateMillis ?: return@TextButton
                    open = false
                    onSelected(DateUtils.formatDate(Instant.ofEpochMilli(millis).atZone(ZoneOffset.UTC).toLocalDate()))
                }) { Text("اختيار") }
            },
            dismissButton = { TextButton(onClick = { open = false }, modifier = Modifier.heightIn(min = TamamDesignTokens.actionMinHeight)) { Text("إلغاء") } }
        ) {
            DatePicker(
                state = state,
                title = { Text("اختيار التاريخ", modifier = Modifier.padding(16.dp)) },
                headline = {
                    Text(
                        state.selectedDateMillis?.let { DateUtils.formatDate(Instant.ofEpochMilli(it).atZone(ZoneOffset.UTC).toLocalDate()) } ?: "لم يحدد تاريخ",
                        modifier = Modifier.padding(horizontal = 16.dp)
                    )
                },
                showModeToggle = true
            )
        }
    }
}
