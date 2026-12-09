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
import androidx.compose.foundation.layout.width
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
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.openappslabs.sync.ui.ClipboardItemDto
import com.openappslabs.sync.ui.SyncUiState
import com.openappslabs.sync.ui.components.AtButton
import com.openappslabs.sync.ui.components.AtCard
import com.openappslabs.sync.ui.components.AtDialog
import com.openappslabs.sync.ui.components.AtIcons
import com.openappslabs.sync.ui.components.AtIconButton
import com.openappslabs.sync.ui.components.ButtonVariant
import com.openappslabs.sync.ui.components.CardDivider
import com.openappslabs.sync.ui.components.ConfirmDialog
import com.openappslabs.sync.ui.components.DialogHeader
import com.openappslabs.sync.ui.components.EmptyState
import com.openappslabs.sync.ui.components.FilterChip
import com.openappslabs.sync.ui.components.IconBadge
import com.openappslabs.sync.ui.components.ScreenScaffold
import com.openappslabs.sync.ui.components.SearchField
import com.openappslabs.sync.ui.components.SectionHeader
import com.openappslabs.sync.ui.components.StatusPill
import com.openappslabs.sync.ui.components.Tone
import com.openappslabs.sync.ui.fmtDateTime
import com.openappslabs.sync.ui.humanBytes
import com.openappslabs.sync.ui.kindIcon
import com.openappslabs.sync.ui.kindLabel
import com.openappslabs.sync.ui.theme.Atena
import com.openappslabs.sync.ui.theme.Spacing

@Composable
fun ClipboardScreen(state: SyncUiState) {
    val colors = Atena.colors
    val cs = state.clipboardState
    var confirmClear by remember { mutableStateOf(false) }
    var settingsOpen by remember { mutableStateOf(false) }

    ScreenScaffold(
        title = "Clipboard",
        subtitle = when {
            !cs.enabled -> "Desligado neste daemon"
            cs.paused -> "Sincronização pausada"
            else -> "Histórico compartilhado com os outros dispositivos"
        },
        actions = {
            AtIconButton(
                icon = AtIcons.Settings,
                label = "Configurações do clipboard",
                onClick = { settingsOpen = true }
            )
        }
    ) {
        item("control") {
            AtCard(
                Modifier.fillMaxWidth(),
                borderColor = if (cs.paused) colors.warning.copy(alpha = 0.35f) else colors.border
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconBadge(
                        AtIcons.Clipboard,
                        tone = when {
                            !cs.enabled -> Tone.Neutral
                            cs.paused -> Tone.Warning
                            else -> Tone.Success
                        },
                        size = 42.dp
                    )
                    Spacer(Modifier.size(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(
                            when {
                                !cs.enabled -> "Clipboard desligado"
                                cs.paused -> "Sincronização pausada"
                                else -> "Sincronização ativa"
                            },
                            style = MaterialTheme.typography.titleMedium,
                            color = colors.text
                        )
                        Text(
                            when {
                                !cs.enabled ->
                                    "O daemon está com o clipboard desligado (ATENA_SYNC_CLIPBOARD=0)."
                                cs.paused ->
                                    "Nada entra nem sai. Use antes de copiar uma senha."
                                else ->
                                    "${cs.items} itens · ${humanBytes(cs.bytes)} usados · limite ${humanBytes(cs.maxBytes)} por item"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.textMuted
                        )
                    }
                    Switch(
                        checked = !cs.paused,
                        onCheckedChange = { state.setClipboardPaused(!it) },
                        enabled = cs.enabled && !state.busy,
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
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(Spacing.sm)
                ) {
                    AtButton(
                        "Enviar clipboard atual",
                        { state.sendSystemClipboard() },
                        icon = AtIcons.Send,
                        enabled = cs.enabled && !cs.paused && !state.busy
                    )
                    AtButton(
                        "Limpar histórico",
                        { confirmClear = true },
                        variant = ButtonVariant.Secondary,
                        icon = AtIcons.Trash,
                        enabled = cs.items > 0 && !state.busy
                    )
                }
                Spacer(Modifier.height(10.dp))
                Text(
                    "No desktop, o clipboard é lido quando você usa Enviar clipboard atual. No Android, a leitura " +
                        "automática em segundo plano é limitada pelo sistema: depende de abrir o app ou usar o teclado Atena.",
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.textMuted
                )
            }
        }

        item("search") {
            Column(verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                SearchField(
                    value = state.clipboardQuery,
                    onValueChange = { state.clipboardQuery = it },
                    placeholder = "Pesquisar no histórico",
                    modifier = Modifier.fillMaxWidth()
                )
                Row(horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                    FilterChip("Todos", state.clipboardKind == "all") { state.clipboardKind = "all" }
                    FilterChip("Texto", state.clipboardKind == "text") { state.clipboardKind = "text" }
                    FilterChip("Imagem", state.clipboardKind == "image") { state.clipboardKind = "image" }
                    FilterChip("Arquivo", state.clipboardKind == "files") { state.clipboardKind = "files" }
                }
            }
        }

        item("history-header") {
            SectionHeader(
                "Histórico",
                when {
                    state.clipboardItems.items.isEmpty() -> "Nada copiado ainda"
                    else -> "${state.filteredClipboard.size} de ${state.clipboardItems.items.size} itens"
                },
                Modifier.padding(top = Spacing.xs)
            )
        }

        val items = state.filteredClipboard
        if (items.isEmpty()) {
            item("history-empty") {
                if (state.clipboardItems.items.isEmpty()) {
                    EmptyState(
                        icon = AtIcons.Clipboard,
                        title = "Seu histórico está vazio",
                        hint = "Copie um texto aqui e use Enviar clipboard atual, ou copie algo no outro aparelho."
                    )
                } else {
                    EmptyState(
                        icon = AtIcons.Search,
                        title = "Nenhum item encontrado",
                        hint = "Ajuste a busca ou troque o filtro de tipo."
                    )
                }
            }
        } else {
            items(items, key = { it.itemId }) { item ->
                ClipboardRow(
                    item = item,
                    onCopy = { state.copyText(item.text) },
                    onReapply = { state.reapplyClipboard(item.itemId) },
                    reapplyEnabled = !state.busy
                )
            }
        }
    }

    if (confirmClear) {
        ConfirmDialog(
            title = "Limpar histórico?",
            message = "Todos os itens do clipboard serão removidos neste daemon e nos outros dispositivos " +
                "na próxima sincronização. Esta ação não pode ser desfeita.",
            confirmLabel = "Limpar",
            destructive = true,
            onConfirm = { state.clearClipboard() },
            onDismiss = { confirmClear = false }
        )
    }

    if (settingsOpen) {
        ClipboardSettingsDialog(state) { settingsOpen = false }
    }
}

@Composable
private fun ClipboardRow(
    item: ClipboardItemDto,
    onCopy: () -> Unit,
    onReapply: () -> Unit,
    reapplyEnabled: Boolean
) {
    val colors = Atena.colors
    val preview = when (item.kind) {
        "image" -> item.fileName.ifBlank { "Imagem copiada" }
        "files" -> item.fileName.ifBlank { "Arquivo copiado" }
        else -> item.text.lineSequence().firstOrNull().orEmpty().ifBlank { "(vazio)" }
    }
    AtCard(Modifier.fillMaxWidth(), padding = 14.dp) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconBadge(
                kindIcon(item.kind),
                tone = when {
                    item.skipped -> Tone.Warning
                    item.applied -> Tone.Success
                    else -> Tone.Accent
                }
            )
            Spacer(Modifier.size(12.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    preview,
                    style = MaterialTheme.typography.titleMedium,
                    color = colors.text,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(Modifier.height(2.dp))
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        kindLabel(item.kind),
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
                    if (item.sizeBytes > 0) {
                        Text("·", style = MaterialTheme.typography.bodySmall, color = colors.textMuted)
                        Text(
                            humanBytes(item.sizeBytes),
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.textMuted
                        )
                    }
                }
                Spacer(Modifier.height(6.dp))
                StatusPill(
                    when {
                        item.skipped -> "Grande demais para sincronizar"
                        item.applied -> "Aplicado neste dispositivo"
                        else -> "No histórico"
                    },
                    when {
                        item.skipped -> Tone.Warning
                        item.applied -> Tone.Success
                        else -> Tone.Neutral
                    }
                )
            }
            Spacer(Modifier.width(Spacing.sm))
            Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (item.kind == "text" && item.text.isNotBlank()) {
                    AtButton("Copiar", onCopy, variant = ButtonVariant.Secondary)
                }
                if (!item.skipped) {
                    AtButton(
                        "Reaplicar",
                        onReapply,
                        variant = ButtonVariant.Secondary,
                        enabled = reapplyEnabled
                    )
                }
            }
        }
        if (item.kind == "text" && item.text.length > preview.length) {
            Spacer(Modifier.height(8.dp))
            Text(
                item.text.take(240),
                style = MaterialTheme.typography.bodySmall,
                fontFamily = FontFamily.Default,
                color = colors.textMuted,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun ClipboardSettingsDialog(state: SyncUiState, onClose: () -> Unit) {
    val colors = Atena.colors
    val cs = state.clipboardState
    AtDialog(onDismiss = onClose) {
        DialogHeader(
            title = "Configurações do clipboard",
            subtitle = "Limites e sincronização",
            onClose = onClose
        )
        Spacer(Modifier.height(Spacing.lg))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Sincronização", style = MaterialTheme.typography.titleMedium, color = colors.text)
                Text(
                    if (cs.paused) "Pausada — nada entra nem sai" else "Ativa",
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.textMuted
                )
            }
            Switch(
                checked = !cs.paused,
                onCheckedChange = { state.setClipboardPaused(!it) },
                enabled = cs.enabled && !state.busy,
                colors = SwitchDefaults.colors(
                    checkedTrackColor = colors.primary,
                    checkedThumbColor = colors.onPrimary,
                    uncheckedTrackColor = colors.surfaceAlt,
                    uncheckedThumbColor = colors.textMuted
                )
            )
        }
        Spacer(Modifier.height(Spacing.md))
        CardDivider()
        Spacer(Modifier.height(Spacing.md))
        Text("Itens no histórico", style = MaterialTheme.typography.bodySmall, color = colors.textMuted)
        Text("${cs.items}", style = MaterialTheme.typography.titleLarge, color = colors.text)
        Spacer(Modifier.height(Spacing.sm))
        Text("Armazenamento usado", style = MaterialTheme.typography.bodySmall, color = colors.textMuted)
        Text(
            "${humanBytes(cs.bytes)} de ${cs.history.takeIf { it > 0 }?.let { "$it itens" } ?: "histórico do daemon"}",
            style = MaterialTheme.typography.titleMedium,
            color = colors.text
        )
        Spacer(Modifier.height(Spacing.sm))
        Text("Limite por item", style = MaterialTheme.typography.bodySmall, color = colors.textMuted)
        Text(humanBytes(cs.maxBytes), style = MaterialTheme.typography.titleMedium, color = colors.text)
        Spacer(Modifier.height(Spacing.md))
        Text(
            "O limite vem da configuração do daemon. Alterar pausa, limites e retenção exige mudar o daemon, " +
                "não esta tela.",
            style = MaterialTheme.typography.bodySmall,
            color = colors.textMuted
        )
    }
}
