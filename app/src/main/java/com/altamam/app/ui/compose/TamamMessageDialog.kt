package com.altamam.app.ui.compose

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.res.painterResource
import com.altamam.app.R
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy

/** Scrollable, RTL-themed confirmation; no sensitive state saved in a Bundle. */
@Composable
internal fun TamamMessageDialog(
    title: String,
    message: String,
    positive: String,
    negative: String?,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
    warning: Boolean = false
) {
    val ext = LocalAlTamamColors.current
    AlertDialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
        shape = MaterialTheme.shapes.large,
        title = {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(TamamDesignTokens.sectionGap)) {
                if (warning) {
                    Icon(painterResource(R.drawable.ic_tamam_warning), contentDescription = null,
                        tint = TamamReadableAccent(LocalAlTamamColors.current.warning),
                        modifier = Modifier.size(TamamDesignTokens.standardIconSize))
                }
                Text(title, style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f).semantics { heading() })
            }
        },
        text = {
            Column(Modifier.heightIn(max = TamamDesignTokens.dialogTextMaxHeight).verticalScroll(rememberScrollState())) {
                Text(message, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface, modifier = Modifier.fillMaxWidth())
            }
        },
        confirmButton = {
            if (negative != null) Button(onClick = onConfirm, shape = MaterialTheme.shapes.small, modifier = Modifier.heightIn(min = TamamDesignTokens.actionMinHeight),
                colors = if (warning) ButtonDefaults.buttonColors(containerColor = ext.warningContainer, contentColor = readableForeground(ext.warning, ext.warningContainer)) else ButtonDefaults.buttonColors()) { Text(positive) }
            else TextButton(onClick = onConfirm, modifier = Modifier.heightIn(min = TamamDesignTokens.actionMinHeight)) { Text(positive) }
        },
        dismissButton = { negative?.let { TextButton(onClick = onDismiss, modifier = Modifier.heightIn(min = TamamDesignTokens.actionMinHeight)) { Text(it) } } }
    )
}
