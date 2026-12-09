/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Atena Sync
 */

package com.openappslabs.sync.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.openappslabs.sync.ui.NotificationItemDto
import com.openappslabs.sync.ui.SyncUiState
import com.openappslabs.sync.ui.components.AtButton
import com.openappslabs.sync.ui.components.AtCard
import com.openappslabs.sync.ui.components.AtIcons
import com.openappslabs.sync.ui.components.ButtonVariant
import com.openappslabs.sync.ui.components.CardDivider
import com.openappslabs.sync.ui.components.ConfirmDialog
import com.openappslabs.sync.ui.components.EmptyState
import com.openappslabs.sync.ui.components.IconBadge
import com.openappslabs.sync.ui.components.ScreenScaffold
import com.openappslabs.sync.ui.components.SectionHeader
import com.openappslabs.sync.ui.components.StatusPill
import com.openappslabs.sync.ui.components.Tone
import com.openappslabs.sync.ui.fmtDateTime
import com.openappslabs.sync.ui.theme.Atena
import com.openappslabs.sync.ui.theme.Spacing

@Composable
fun NotificationsScreen(state: SyncUiState) {
    val colors = Atena.colors
    val ns = state.notificationState
    var confirmClear by remember { mutableStateOf(false) }

    ScreenScaffold(
        title = "Notificações",
        subtitle = when {
            !ns.enabled -> "Desligado neste daemon"
            ns.paused -> "Espelhamento pausado"
            else -> "Espelhamento entre dispositivos"
        }
    ) {
        item("control") {
            AtCard(
                Modifier.fillMaxWidth(),
                borderColor = if (ns.paused) colors.warning.copy(alpha = 0.35f) else colors.border
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconBadge(
                        AtIcons.Bell,
                        tone = when {
                            !ns.enabled -> Tone.Neutral
                            ns.paused -> Tone.Warning
                            else -> Tone.Success
                        },
                        size = 42.dp
                    )
                    Spacer(Modifier.size(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(
                            when {
                                !ns.enabled -> "Desligado"
                                ns.paused -> "Espelhamento pausado"
                                else -> "Espelhamento ativo"
                            },
                            style = MaterialTheme.typography.titleMedium,
                            color = colors.text
                        )
                        Text(
                            when {
                                !ns.enabled -> "O daemon está com as notificações desligadas (ATENA_SYNC_NOTIFICATIONS=0)."
                                ns.paused -> "Nada entra nem sai enquanto estiver pausado."
                                ns.capture && ns.apply -> "${ns.items} itens · nos dois sentidos"
                                ns.capture -> "${ns.items} itens · só saída: o PC envia, mas não exibe o que chega"
                                else -> "${ns.items} itens · só entrada: o que chega do celular aparece aqui"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.textMuted
                        )
                    }
                    Switch(
                        checked = !ns.paused,
                        onCheckedChange = { state.setNotificationPaused(!it) },
                        enabled = ns.enabled && !state.busy,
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
                Spacer(Modifier.height(14.dp))
                CardDivider()
                Spacer(Modifier.height(12.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                    AtButton(
                        "Limpar histórico",
                        { confirmClear = true },
                        variant = ButtonVariant.Secondary,
                        icon = AtIcons.Trash,
                        enabled = ns.items > 0 && !state.busy
                    )
                }
                Spacer(Modifier.height(8.dp))
                Text(
                    "Notificações espelhadas são somente leitura: não há dispensar nem responder pelo outro aparelho.",
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.textMuted
                )
            }
        }

        item("history-header") {
            SectionHeader(
                "Histórico",
                "${state.notificationItems.items.size} itens",
                Modifier.padding(top = Spacing.xs)
            )
        }

        val items = state.notificationItems.items.asReversed()
        if (items.isEmpty()) {
            item("history-empty") {
                EmptyState(
                    icon = AtIcons.Bell,
                    title = "Nenhuma notificação ainda",
                    hint = "Quando um app notificar no outro dispositivo, a notificação aparece aqui."
                )
            }
        } else {
            items(items, key = { it.itemId }) { item ->
                NotificationRow(item) { state.reapplyNotification(item.itemId) }
            }
        }
    }

    if (confirmClear) {
        ConfirmDialog(
            title = "Limpar notificações?",
            message = "O histórico de notificações será removido neste daemon.",
            confirmLabel = "Limpar",
            destructive = true,
            onConfirm = { state.clearNotifications() },
            onDismiss = { confirmClear = false }
        )
    }
}

@Composable
private fun NotificationRow(item: NotificationItemDto, onReapply: () -> Unit) {
    val colors = Atena.colors
    val headline = item.title.ifBlank { item.appName.ifBlank { item.appId } }.ifBlank { "(sem título)" }
    AtCard(Modifier.fillMaxWidth(), padding = 14.dp) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconBadge(AtIcons.Bell, tone = if (item.applied) Tone.Success else Tone.Accent)
            Spacer(Modifier.size(12.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    headline,
                    style = MaterialTheme.typography.titleMedium,
                    color = colors.text,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (item.body.isNotBlank()) {
                    Text(
                        item.body,
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.textMuted,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Spacer(Modifier.height(4.dp))
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        item.appName.ifBlank { item.appId }.ifBlank { "app" },
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.textMuted
                    )
                    Text("·", style = MaterialTheme.typography.bodySmall, color = colors.textMuted)
                    Text(
                        item.originName.ifBlank { item.originDeviceId.take(8) },
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.textMuted,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text("·", style = MaterialTheme.typography.bodySmall, color = colors.textMuted)
                    Text(
                        fmtDateTime(item.createdAt),
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.textMuted
                    )
                }
                if (item.applied) {
                    Spacer(Modifier.height(6.dp))
                    StatusPill("Exibida neste dispositivo", Tone.Success)
                }
            }
            Spacer(Modifier.size(Spacing.sm))
            AtButton("Reexibir", onReapply, variant = ButtonVariant.Secondary)
        }
    }
}
