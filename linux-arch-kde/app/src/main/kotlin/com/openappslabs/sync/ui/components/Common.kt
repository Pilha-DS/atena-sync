/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Atena Sync
 */

package com.openappslabs.sync.ui.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.openappslabs.sync.ui.humanRate
import com.openappslabs.sync.ui.theme.Atena
import com.openappslabs.sync.ui.theme.ButtonShape
import com.openappslabs.sync.ui.theme.CardShape
import com.openappslabs.sync.ui.theme.FieldShape
import com.openappslabs.sync.ui.theme.IconShape
import com.openappslabs.sync.ui.theme.Motion
import com.openappslabs.sync.ui.theme.PillShape
import com.openappslabs.sync.ui.theme.Spacing

enum class Tone { Neutral, Accent, Success, Error, Warning }

@Composable
fun toneColor(tone: Tone): Color {
    val colors = Atena.colors
    return when (tone) {
        Tone.Neutral -> colors.textMuted
        Tone.Accent -> colors.accentText
        Tone.Success -> colors.success
        Tone.Error -> colors.error
        Tone.Warning -> colors.warning
    }
}

@Composable
fun toneContainer(tone: Tone): Color {
    val colors = Atena.colors
    return when (tone) {
        Tone.Neutral -> colors.surfaceAlt
        Tone.Accent -> colors.primaryContainer
        Tone.Success -> colors.successContainer
        Tone.Error -> colors.errorContainer
        Tone.Warning -> colors.primaryContainer
    }
}

@Composable
fun StatusPill(text: String, tone: Tone, modifier: Modifier = Modifier) {
    Row(
        modifier
            .clip(PillShape)
            .background(toneContainer(tone))
            .padding(horizontal = 10.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp)
    ) {
        Box(Modifier.size(6.dp).clip(CircleShape).background(toneColor(tone)))
        Text(
            text,
            style = MaterialTheme.typography.labelSmall,
            color = toneColor(tone),
            maxLines = 1
        )
    }
}

@Composable
fun StatusDot(tone: Tone, size: Dp = 8.dp, modifier: Modifier = Modifier) {
    Box(modifier.size(size).clip(CircleShape).background(toneColor(tone)))
}

@Composable
fun AtCard(
    modifier: Modifier = Modifier,
    padding: Dp = Spacing.lg,
    containerColor: Color = Atena.colors.surface,
    borderColor: Color = Atena.colors.border,
    onClick: (() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit
) {
    val colors = Atena.colors
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val background by animateColorAsState(
        targetValue = if (onClick != null && hovered) colors.surfaceAlt else containerColor,
        animationSpec = tween(Motion.fast),
        label = "card-bg"
    )
    Column(
        modifier
            .clip(CardShape)
            .background(background)
            .border(1.dp, borderColor, CardShape)
            .then(if (onClick != null) Modifier.hoverable(interaction).clickable { onClick() } else Modifier)
            .padding(padding),
        content = content
    )
}

@Composable
fun CardDivider(modifier: Modifier = Modifier) {
    Box(modifier.fillMaxWidth().height(1.dp).background(Atena.colors.border))
}

@Composable
fun SectionHeader(
    title: String,
    subtitle: String? = null,
    modifier: Modifier = Modifier,
    trailing: @Composable (() -> Unit)? = null
) {
    val colors = Atena.colors
    Row(
        modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                title,
                style = MaterialTheme.typography.titleLarge,
                color = colors.text
            )
            if (!subtitle.isNullOrBlank()) {
                Spacer(Modifier.height(2.dp))
                Text(subtitle, style = MaterialTheme.typography.bodySmall, color = colors.textMuted)
            }
        }
        trailing?.invoke()
    }
}

@Composable
fun PageTitle(
    title: String,
    subtitle: String? = null,
    modifier: Modifier = Modifier,
    actions: @Composable (() -> Unit)? = null
) {
    val colors = Atena.colors
    Row(modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.headlineSmall, color = colors.text)
            if (!subtitle.isNullOrBlank()) {
                Spacer(Modifier.height(3.dp))
                Text(subtitle, style = MaterialTheme.typography.bodyMedium, color = colors.textMuted)
            }
        }
        actions?.invoke()
    }
}

enum class ButtonVariant { Primary, Secondary, Danger }

@Composable
fun AtButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    variant: ButtonVariant = ButtonVariant.Primary,
    icon: ImageVector? = null
) {
    val colors = Atena.colors
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val active = enabled && hovered
    val container = when (variant) {
        ButtonVariant.Primary -> if (active) colors.primary else colors.primary.copy(alpha = 0.92f)
        ButtonVariant.Secondary -> if (active) colors.border else colors.surfaceAlt
        ButtonVariant.Danger -> if (active) colors.errorContainer else colors.surfaceAlt
    }
    val content = when (variant) {
        ButtonVariant.Primary -> colors.onPrimary
        ButtonVariant.Secondary -> colors.text
        ButtonVariant.Danger -> colors.error
    }.let { if (enabled) it else colors.textMuted.copy(alpha = 0.65f) }

    Row(
        modifier
            .heightIn(min = 40.dp)
            .clip(ButtonShape)
            .background(container)
            .then(
                if (variant == ButtonVariant.Danger) Modifier.border(1.dp, colors.border, ButtonShape)
                else Modifier
            )
            .then(
                if (enabled) Modifier.hoverable(interaction).clickable { onClick() }
                else Modifier
            )
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        if (icon != null) Icon(icon, null, tint = content, modifier = Modifier.size(17.dp))
        Text(
            text,
            style = MaterialTheme.typography.labelLarge,
            fontWeight = if (variant == ButtonVariant.Primary) FontWeight.SemiBold else FontWeight.Medium,
            color = content,
            maxLines = 1
        )
    }
}

@Composable
fun AtIconButton(
    icon: ImageVector,
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    selected: Boolean = false,
    enabled: Boolean = true,
    badge: Int = 0
) {
    val colors = Atena.colors
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val tint = when {
        !enabled -> colors.textMuted.copy(alpha = 0.5f)
        selected -> colors.accentText
        else -> colors.text
    }
    Box(
        modifier
            .size(40.dp)
            .clip(IconShape)
            .background(
                when {
                    selected -> colors.primaryContainer
                    hovered -> colors.surfaceAlt
                    else -> Color.Transparent
                }
            )
            .then(if (enabled) Modifier.hoverable(interaction).clickable { onClick() } else Modifier),
        contentAlignment = Alignment.Center
    ) {
        Icon(icon, label, tint = tint, modifier = Modifier.size(20.dp))
        if (badge > 0) {
            Box(
                Modifier
                    .align(Alignment.TopEnd)
                    .padding(3.dp)
                    .size(16.dp)
                    .clip(CircleShape)
                    .background(colors.primary),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    if (badge > 9) "9+" else "$badge",
                    style = MaterialTheme.typography.labelSmall,
                    color = colors.onPrimary
                )
            }
        }
    }
}

@Composable
fun EmptyState(
    icon: ImageVector,
    title: String,
    hint: String,
    modifier: Modifier = Modifier,
    action: @Composable (() -> Unit)? = null
) {
    val colors = Atena.colors
    Column(
        modifier.fillMaxWidth().padding(vertical = Spacing.xxl),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Box(
            Modifier.size(46.dp).clip(IconShape).background(colors.surfaceAlt),
            contentAlignment = Alignment.Center
        ) {
            Icon(icon, null, tint = colors.textMuted, modifier = Modifier.size(22.dp))
        }
        Spacer(Modifier.height(Spacing.md))
        Text(title, style = MaterialTheme.typography.titleMedium, color = colors.text)
        Spacer(Modifier.height(4.dp))
        Text(
            hint,
            style = MaterialTheme.typography.bodySmall,
            color = colors.textMuted,
            textAlign = androidx.compose.ui.text.style.TextAlign.Center,
            modifier = Modifier.widthIn(max = 420.dp)
        )
        if (action != null) {
            Spacer(Modifier.height(Spacing.md))
            action()
        }
    }
}

@Composable
fun IconBadge(icon: ImageVector, tone: Tone = Tone.Accent, size: Dp = 38.dp) {
    val colors = Atena.colors
    Box(
        Modifier.size(size).clip(IconShape).background(toneContainer(tone)),
        contentAlignment = Alignment.Center
    ) {
        Icon(icon, null, tint = toneColor(tone), modifier = Modifier.size(size * 0.5f))
    }
}

@Composable
fun SettingRow(
    icon: ImageVector,
    title: String,
    description: String?,
    onClick: (() -> Unit)?,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    trailing: @Composable (() -> Unit)? = null
) {
    val colors = Atena.colors
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    Row(
        modifier
            .fillMaxWidth()
            .background(if (hovered && onClick != null) colors.surfaceAlt else Color.Transparent)
            .then(
                if (onClick != null && enabled) Modifier.hoverable(interaction).clickable { onClick() }
                else Modifier
            )
            .padding(horizontal = Spacing.lg, vertical = Spacing.md),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Spacing.md)
    ) {
        IconBadge(icon, tone = if (enabled) Tone.Accent else Tone.Neutral, size = 36.dp)
        Column(Modifier.weight(1f)) {
            Text(
                title,
                style = MaterialTheme.typography.titleMedium,
                color = if (enabled) colors.text else colors.textMuted
            )
            if (!description.isNullOrBlank()) {
                Text(
                    description,
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.textMuted,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        if (trailing != null) {
            trailing()
        } else if (onClick != null) {
            Icon(AtIcons.ChevronRight, null, tint = colors.textMuted, modifier = Modifier.size(18.dp))
        }
    }
}

@Composable
fun ToggleRow(
    title: String,
    description: String?,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    icon: ImageVector? = null,
    statusLabel: String? = null,
    statusTone: Tone = Tone.Neutral
) {
    val colors = Atena.colors
    Row(
        modifier
            .fillMaxWidth()
            .padding(horizontal = Spacing.lg, vertical = Spacing.md),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Spacing.md)
    ) {
        if (icon != null) {
            IconBadge(icon, tone = if (enabled) Tone.Accent else Tone.Neutral, size = 36.dp)
        }
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    title,
                    style = MaterialTheme.typography.titleMedium,
                    color = if (enabled) colors.text else colors.textMuted
                )
                if (statusLabel != null) StatusPill(statusLabel, statusTone)
            }
            if (!description.isNullOrBlank()) {
                Text(
                    description,
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.textMuted,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            enabled = enabled,
            colors = SwitchDefaults.colors(
                checkedTrackColor = colors.primary,
                checkedThumbColor = colors.onPrimary,
                checkedBorderColor = colors.primary,
                uncheckedTrackColor = colors.surfaceAlt,
                uncheckedThumbColor = colors.textMuted,
                uncheckedBorderColor = colors.border
            )
        )
    }
}

@Composable
fun KeyValueRow(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
    mono: Boolean = false,
    valueColor: Color? = null
) {
    val colors = Atena.colors
    Row(
        modifier.fillMaxWidth().padding(vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            label,
            style = MaterialTheme.typography.bodySmall,
            color = colors.textMuted,
            modifier = Modifier.widthIn(min = 120.dp)
        )
        Text(
            value,
            style = MaterialTheme.typography.bodyMedium,
            fontFamily = if (mono) FontFamily.Monospace else FontFamily.Default,
            color = valueColor ?: colors.text,
            modifier = Modifier.weight(1f),
            maxLines = 2,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
fun SearchField(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    modifier: Modifier = Modifier
) {
    val colors = Atena.colors
    var focused by remember { mutableStateOf(false) }
    Row(
        modifier
            .heightIn(min = 38.dp)
            .clip(FieldShape)
            .background(colors.background)
            .border(1.dp, if (focused) colors.primary else colors.border, FieldShape)
            .padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Icon(AtIcons.Search, null, tint = colors.textMuted, modifier = Modifier.size(16.dp))
        Box(Modifier.weight(1f)) {
            if (value.isEmpty()) {
                Text(placeholder, style = MaterialTheme.typography.bodyMedium, color = colors.textMuted)
            }
            BasicTextField(
                value = value,
                onValueChange = onValueChange,
                textStyle = MaterialTheme.typography.bodyMedium.copy(color = colors.text),
                singleLine = true,
                cursorBrush = SolidColor(colors.primary),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = {}),
                modifier = Modifier
                    .fillMaxWidth()
                    .onFocusChanged { focused = it.isFocused }
            )
        }
        if (value.isNotEmpty()) {
            Icon(
                AtIcons.Close,
                "Limpar busca",
                tint = colors.textMuted,
                modifier = Modifier.size(15.dp).clickable { onValueChange("") }
            )
        }
    }
}

@Composable
fun FilterChip(text: String, selected: Boolean, onClick: () -> Unit) {
    val colors = Atena.colors
    Row(
        Modifier
            .clip(PillShape)
            .background(if (selected) colors.primaryContainer else colors.surfaceAlt)
            .border(1.dp, if (selected) colors.primary.copy(alpha = 0.45f) else colors.border, PillShape)
            .clickable { onClick() }
            .padding(horizontal = 12.dp, vertical = 6.dp)
    ) {
        Text(
            text,
            style = MaterialTheme.typography.labelMedium,
            color = if (selected) colors.accentText else colors.textMuted
        )
    }
}

/**
 * Token display: masked by default because the value is a shared secret. The
 * copy button always copies the real token.
 */
@Composable
fun TokenBox(
    token: String,
    revealed: Boolean,
    onToggleReveal: () -> Unit,
    onCopy: () -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = Atena.colors
    val mask = remember(token) { "•".repeat(token.length.coerceIn(8, 24)) }
    Row(
        modifier
            .fillMaxWidth()
            .clip(FieldShape)
            .background(colors.background)
            .border(1.dp, colors.border, FieldShape)
            .padding(start = 12.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            if (token.isBlank()) "—" else if (revealed) token else mask,
            fontFamily = FontFamily.Monospace,
            style = MaterialTheme.typography.bodyMedium,
            color = colors.text,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f)
        )
        AtIconButton(
            icon = if (revealed) AtIcons.EyeOff else AtIcons.Eye,
            label = if (revealed) "Ocultar token" else "Revelar token",
            onClick = onToggleReveal,
            enabled = token.isNotBlank()
        )
        AtIconButton(
            icon = AtIcons.Copy,
            label = "Copiar token",
            onClick = onCopy,
            enabled = token.isNotBlank()
        )
    }
}

@Composable
fun ConfirmDialog(
    title: String,
    message: String,
    confirmLabel: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    destructive: Boolean = false
) {
    val colors = Atena.colors
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title, color = colors.text) },
        text = { Text(message, color = colors.textMuted, style = MaterialTheme.typography.bodyMedium) },
        confirmButton = {
            TextButton(onClick = {
                onConfirm()
                onDismiss()
            }) {
                Text(confirmLabel, color = if (destructive) colors.error else colors.accentText)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancelar", color = colors.textMuted) }
        },
        containerColor = colors.surface,
        titleContentColor = colors.text,
        textContentColor = colors.textMuted,
        shape = CardShape
    )
}

@Composable
fun SnackbarBar(message: String, modifier: Modifier = Modifier) {
    val colors = Atena.colors
    Row(
        modifier
            .clip(FieldShape)
            .background(colors.primary)
            .padding(horizontal = 16.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Icon(AtIcons.Check, null, tint = colors.onPrimary, modifier = Modifier.size(16.dp))
        Text(message, style = MaterialTheme.typography.bodyMedium, color = colors.onPrimary, maxLines = 2)
    }
}

@Composable
fun ErrorBanner(message: String, modifier: Modifier = Modifier, onRetry: (() -> Unit)? = null) {
    val colors = Atena.colors
    Row(
        modifier
            .fillMaxWidth()
            .clip(FieldShape)
            .background(colors.errorContainer)
            .border(1.dp, colors.error.copy(alpha = 0.35f), FieldShape)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Icon(AtIcons.Alert, null, tint = colors.error, modifier = Modifier.size(16.dp))
        Text(
            message,
            style = MaterialTheme.typography.bodySmall,
            color = colors.error,
            modifier = Modifier.weight(1f)
        )
        if (onRetry != null) {
            Text(
                "Tentar de novo",
                style = MaterialTheme.typography.labelMedium,
                color = colors.error,
                modifier = Modifier.clickable { onRetry() }
            )
        }
    }
}

/** `↑ 4 KB/s   ↓ 2 KB/s   · 19 ms` — shared by every connection card. */
@Composable
fun TransferMetrics(
    latencyMs: Long?,
    upBytesPerSec: Double?,
    downBytesPerSec: Double?,
    modifier: Modifier = Modifier
) {
    val colors = Atena.colors
    Row(
        modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Spacing.md)
    ) {
        Text(
            if (latencyMs == null || latencyMs <= 0L) "latência —" else "latência $latencyMs ms",
            style = MaterialTheme.typography.bodySmall,
            color = colors.textMuted
        )
        if (upBytesPerSec != null) {
            Text("↑ ${humanRate(upBytesPerSec)}", style = MaterialTheme.typography.bodySmall, color = colors.textMuted)
        }
        if (downBytesPerSec != null) {
            Text("↓ ${humanRate(downBytesPerSec)}", style = MaterialTheme.typography.bodySmall, color = colors.textMuted)
        }
    }
}

@Composable
fun LabelValue(label: String, value: String, mono: Boolean = false) {
    val colors = Atena.colors
    Column {
        Text(label, style = MaterialTheme.typography.labelSmall, color = colors.textMuted)
        Text(
            value,
            style = MaterialTheme.typography.titleSmall,
            fontFamily = if (mono) FontFamily.Monospace else FontFamily.Default,
            color = colors.text
        )
    }
}

@Composable
fun Muted(text: String, modifier: Modifier = Modifier, style: TextStyle? = null) {
    Text(
        text,
        style = style ?: MaterialTheme.typography.bodySmall,
        color = Atena.colors.textMuted,
        modifier = modifier
    )
}

@Composable
fun BodyText(text: String, modifier: Modifier = Modifier, maxLines: Int = Int.MAX_VALUE) {
    Text(
        text,
        style = MaterialTheme.typography.bodyMedium,
        color = Atena.colors.textMuted,
        modifier = modifier,
        maxLines = maxLines,
        overflow = TextOverflow.Ellipsis
    )
}

@Composable
fun RoundedIconTile(icon: ImageVector, tone: Tone = Tone.Neutral, size: Dp = 42.dp) {
    Box(
        Modifier.size(size).clip(IconShape).background(Atena.colors.surfaceAlt),
        contentAlignment = Alignment.Center
    ) {
        Icon(icon, null, tint = toneColor(tone), modifier = Modifier.size(size * 0.48f))
    }
}

/** Bordered input used by token/hub forms; keeps the same focus treatment everywhere. */
@Composable
fun AtTextField(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    label: String? = null,
    placeholder: String = "",
    mono: Boolean = false,
    secret: Boolean = false,
    enabled: Boolean = true
) {
    val colors = Atena.colors
    var focused by remember { mutableStateOf(false) }
    Column(modifier.fillMaxWidth()) {
        if (label != null) {
            Text(label, style = MaterialTheme.typography.labelMedium, color = colors.textMuted)
            Spacer(Modifier.height(6.dp))
        }
        Box(
            Modifier
                .fillMaxWidth()
                .heightIn(min = 42.dp)
                .clip(FieldShape)
                .background(colors.background)
                .border(
                    1.dp,
                    when {
                        !enabled -> colors.border
                        focused -> colors.primary
                        else -> colors.border
                    },
                    FieldShape
                )
                .padding(horizontal = 12.dp, vertical = 11.dp)
        ) {
            if (value.isEmpty() && placeholder.isNotEmpty()) {
                Text(placeholder, style = MaterialTheme.typography.bodyMedium, color = colors.textMuted)
            }
            BasicTextField(
                value = value,
                onValueChange = onValueChange,
                enabled = enabled,
                singleLine = true,
                textStyle = MaterialTheme.typography.bodyMedium.copy(
                    color = colors.text,
                    fontFamily = if (mono) FontFamily.Monospace else FontFamily.Default
                ),
                cursorBrush = SolidColor(colors.primary),
                visualTransformation = if (secret) {
                    androidx.compose.ui.text.input.PasswordVisualTransformation()
                } else {
                    androidx.compose.ui.text.input.VisualTransformation.None
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .onFocusChanged { focused = it.isFocused }
            )
        }
    }
}

/** Modal surface used by pairing and "sobre" dialogs. */
@Composable
fun AtDialog(
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit
) {
    val colors = Atena.colors
    androidx.compose.ui.window.Dialog(onDismissRequest = onDismiss) {
        Column(
            modifier
                .widthIn(max = 560.dp)
                .fillMaxWidth()
                .clip(CardShape)
                .background(colors.surface)
                .border(1.dp, colors.border, CardShape)
                .padding(Spacing.xl),
            content = content
        )
    }
}

@Composable
fun DialogHeader(title: String, subtitle: String? = null, onClose: () -> Unit) {
    val colors = Atena.colors
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleLarge, color = colors.text)
            if (!subtitle.isNullOrBlank()) {
                Spacer(Modifier.height(2.dp))
                Text(subtitle, style = MaterialTheme.typography.bodySmall, color = colors.textMuted)
            }
        }
        AtIconButton(AtIcons.Close, "Fechar", onClose)
    }
}
