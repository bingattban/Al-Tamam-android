package com.altamam.app.ui.compose

import androidx.annotation.DrawableRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.altamam.app.R

internal enum class TamamBannerTone { INFO, WARNING, DANGER, SUCCESS }

/** Preserve accent hue where possible while meeting readable foreground contrast. */
internal fun readableForeground(preferred: Color, background: Color): Color {
    fun ratio(fg: Color): Float {
        val a = fg.compositeOver(background).luminance()
        val b = background.luminance()
        return (maxOf(a, b) + 0.05f) / (minOf(a, b) + 0.05f)
    }
    if (ratio(preferred) >= 4.5f) return preferred
    val target = if (ratio(Color.White) >= ratio(Color.Black)) Color.White else Color.Black
    for (step in 1..10) {
        val candidate = lerp(preferred, target, step / 10f)
        if (ratio(candidate) >= 4.5f) return candidate
    }
    return target
}

@Composable
internal fun TamamReadableAccent(accent: Color): Color =
    readableForeground(accent, MaterialTheme.colorScheme.surface)

@Composable
internal fun TamamIconBadge(
    @DrawableRes iconRes: Int,
    tint: Color,
    containerColor: Color = tint.copy(alpha = 0.13f),
    modifier: Modifier = Modifier,
    underlay: Color = MaterialTheme.colorScheme.surface
) {
    Box(
        modifier = modifier
            .size(TamamDesignTokens.iconBadgeSize)
            .clip(CircleShape)
            .background(containerColor),
        contentAlignment = Alignment.Center
    ) {
        Icon(
            painter = painterResource(iconRes),
            contentDescription = null,
            tint = readableForeground(tint, containerColor.compositeOver(underlay)),
            modifier = Modifier.size(TamamDesignTokens.standardIconSize)
        )
    }
}

@Composable
internal fun TamamStatusPill(
    text: String,
    containerColor: Color,
    contentColor: Color,
    modifier: Modifier = Modifier,
    underlay: Color = MaterialTheme.colorScheme.surface,
    maxLines: Int = 1
) {
    Surface(
        modifier = modifier,
        color = containerColor,
        contentColor = readableForeground(contentColor, containerColor.compositeOver(underlay)),
        shape = RoundedCornerShape(999.dp)
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.SemiBold,
            maxLines = maxLines,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
        )
    }
}

@Composable
internal fun TamamSectionHeader(
    title: String,
    @DrawableRes iconRes: Int? = null,
    badgeText: String? = null,
    modifier: Modifier = Modifier
) {
    BoxWithConstraints(modifier.fillMaxWidth()) {
        val stackBadge = maxWidth < 280.dp || LocalDensity.current.fontScale >= TamamDesignTokens.largeFontScale || (badgeText?.length ?: 0) > 18
        val badge: @Composable () -> Unit = {
            if (!badgeText.isNullOrBlank()) {
                TamamStatusPill(
                    text = badgeText,
                    containerColor = MaterialTheme.colorScheme.primaryContainer,
                    contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                    modifier = if (stackBadge) Modifier.fillMaxWidth() else Modifier.widthIn(max = maxWidth * 0.40f),
                    maxLines = if (stackBadge) Int.MAX_VALUE else 2
                )
            }
        }
        Column(verticalArrangement = Arrangement.spacedBy(TamamDesignTokens.headingGap)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(TamamDesignTokens.sectionGap)
            ) {
                if (iconRes != null) {
                    Icon(
                        painter = painterResource(iconRes),
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(TamamDesignTokens.standardIconSize)
                    )
                }
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onBackground,
                    modifier = Modifier.weight(1f).semantics { heading() }
                )
                if (!stackBadge) badge()
            }
            if (stackBadge) badge()
        }
    }
}

@Composable
internal fun TamamBanner(
    title: String,
    message: String,
    tone: TamamBannerTone = TamamBannerTone.INFO,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    val ext = LocalAlTamamColors.current
    val (bg, fg, iconRes) = when (tone) {
        TamamBannerTone.DANGER -> Triple(ext.dangerContainer, ext.danger, R.drawable.ic_tamam_warning)
        TamamBannerTone.WARNING -> Triple(ext.warningContainer, ext.warning, R.drawable.ic_tamam_warning)
        TamamBannerTone.SUCCESS -> Triple(ext.successContainer, ext.success, R.drawable.ic_tamam_check)
        TamamBannerTone.INFO -> Triple(ext.infoContainer, ext.info, R.drawable.ic_tamam_notifications)
    }
    val readableTone = readableForeground(fg, bg)
    val readableMessage = readableForeground(MaterialTheme.colorScheme.onSurface, bg)
    Surface(
        modifier = modifier.fillMaxWidth(),
        color = bg,
        contentColor = readableMessage,
        shape = MaterialTheme.shapes.medium,
        border = BorderStroke(TamamDesignTokens.borderWidth, fg.copy(alpha = 0.28f))
    ) {
        Column(Modifier.padding(TamamDesignTokens.bannerPadding), verticalArrangement = Arrangement.spacedBy(TamamDesignTokens.bannerGap)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Icon(painterResource(iconRes), contentDescription = null, tint = readableTone, modifier = Modifier.size(TamamDesignTokens.standardIconSize))
                Text(title, style = MaterialTheme.typography.titleSmall, color = readableTone, modifier = Modifier.weight(1f))
            }
            Text(message, style = MaterialTheme.typography.bodySmall, color = readableMessage)
            if (actionLabel != null && onAction != null) {
                TextButton(
                    onClick = onAction,
                    modifier = Modifier.heightIn(min = TamamDesignTokens.actionMinHeight),
                    colors = ButtonDefaults.textButtonColors(contentColor = readableTone),
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                ) {
                    Text(actionLabel)
                }
            }
        }
    }
}

@Composable
internal fun TamamLoadingState(message: String, modifier: Modifier = Modifier) {
    TamamCard(modifier = modifier) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            CircularProgressIndicator(modifier = Modifier.size(22.dp), strokeWidth = 2.5.dp)
            Text(message, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f))
        }
    }
}

@Composable
internal fun TamamEmptyState(
    title: String,
    subtitle: String? = null,
    @DrawableRes iconRes: Int = R.drawable.ic_tamam_search,
    modifier: Modifier = Modifier
) {
    TamamCard(modifier = modifier) {
        Column(
            Modifier.fillMaxWidth().padding(vertical = 12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            TamamIconBadge(iconRes = iconRes, tint = MaterialTheme.colorScheme.primary)
            Text(title, style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
            if (!subtitle.isNullOrBlank()) {
                Text(
                    subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center
                )
            }
        }
    }
}

@Composable
internal fun TamamSearchField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    enabled: Boolean = true,
    modifier: Modifier = Modifier
) {
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        label = { Text(label) },
        leadingIcon = {
            Icon(
                painter = painterResource(R.drawable.ic_tamam_search),
                contentDescription = null,
                modifier = Modifier.size(18.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant
            )
        },
        trailingIcon = if (value.isNotEmpty() && enabled) {
            {
                TextButton(onClick = { onValueChange("") }, modifier = Modifier.heightIn(min = TamamDesignTokens.actionMinHeight), contentPadding = PaddingValues(horizontal = 6.dp)) {
                    Text("مسح", style = MaterialTheme.typography.labelSmall)
                }
            }
        } else null,
        shape = MaterialTheme.shapes.small,
        singleLine = true,
        enabled = enabled,
        modifier = modifier.fillMaxWidth()
    )
}
