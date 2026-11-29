package com.altamam.app.ui.compose

import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import com.altamam.app.model.UserRole
import com.altamam.app.security.CloudEditPolicy
import java.util.UUID

/** Future hosted editor integration: confirmation submits the exact reviewed revision to the server.
 * Never marks an operation saved locally. */
@Composable
internal fun CloudEditConflictDialog(
    conflict: CloudEditPolicy.Conflict,
    actor: UserRole,
    busy: Boolean,
    onRefresh: () -> Unit,
    onConfirm: (UUID, Long) -> Unit
) {
    AlertDialog(
        onDismissRequest = { if (!busy) onRefresh() },
        shape = MaterialTheme.shapes.large,
        title = { Text("تعارض في التعديل", style = MaterialTheme.typography.titleLarge, modifier = Modifier.semantics { heading() }) },
        text = {
            Text(conflict.message(actor), style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.fillMaxWidth().heightIn(max = TamamDesignTokens.dialogTextMaxHeight).verticalScroll(rememberScrollState()))
        },
        confirmButton = {
            if (conflict.mayConfirm(actor)) {
                TextButton(enabled = !busy, modifier = Modifier.heightIn(min = TamamDesignTokens.actionMinHeight), onClick = { onConfirm(conflict.ticketId, conflict.currentRevision) }) {
                    Text("اعتماد تعديلي")
                }
            } else {
                TextButton(enabled = !busy, modifier = Modifier.heightIn(min = TamamDesignTokens.actionMinHeight), onClick = onRefresh) { Text("تحديث البيانات") }
            }
        },
        dismissButton = {
            if (conflict.mayConfirm(actor)) {
                TextButton(enabled = !busy, modifier = Modifier.heightIn(min = TamamDesignTokens.actionMinHeight), onClick = onRefresh) { Text("إلغاء وتحديث") }
            }
        },
        properties = DialogProperties(dismissOnBackPress = !busy, dismissOnClickOutside = false,
            securePolicy = SecureFlagPolicy.SecureOn)
    )
}
