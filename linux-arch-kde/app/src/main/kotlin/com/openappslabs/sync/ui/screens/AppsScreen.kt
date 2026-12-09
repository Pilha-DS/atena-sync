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
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.MaterialTheme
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
import com.openappslabs.sync.ui.SyncUiState
import com.openappslabs.sync.ui.components.AtCard
import com.openappslabs.sync.ui.components.AtIcons
import com.openappslabs.sync.ui.components.CardDivider
import com.openappslabs.sync.ui.components.EmptyState
import com.openappslabs.sync.ui.components.FilterChip
import com.openappslabs.sync.ui.components.IconBadge
import com.openappslabs.sync.ui.components.ScreenScaffold
import com.openappslabs.sync.ui.components.SectionHeader
import com.openappslabs.sync.ui.components.StatusPill
import com.openappslabs.sync.ui.components.Tone
import com.openappslabs.sync.ui.fmtDateTime
import com.openappslabs.sync.ui.fmtRelative
import com.openappslabs.sync.ui.theme.Atena
import com.openappslabs.sync.ui.theme.Spacing

@Composable
fun AppsScreen(state: SyncUiState) {
    var tab by remember { mutableStateOf(0) }
    val colors = Atena.colors
    ScreenScaffold(
        title = "Apps",
        subtitle = "Aplicativos que sincronizam por este daemon"
    ) {
        item("tabs") {
            Row(horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                FilterChip("Conectados", tab == 0) { tab = 0 }
                FilterChip("Streams", tab == 1) { tab = 1 }
            }
        }

        if (tab == 0) {
            item("apps-header") {
                SectionHeader(
                    "Apps conectados",
                    "${state.status.apps.size} streams ativos",
                    Modifier.padding(top = Spacing.xs)
                )
            }

            val apps = state.status.apps
            if (apps.isEmpty()) {
                item("apps-empty") {
                    AtCard(Modifier.fillMaxWidth()) {
                        EmptyState(
                            icon = AtIcons.Apps,
                            title = "Nenhum app sincronizou ainda",
                            hint = "Abra o Jotter ou a Agenda no celular e no computador para ver os streams aqui."
                        )
                    }
                }
            } else {
                items(apps, key = { "${it.stream}-${it.deviceId}" }) { app ->
                    AtCard(Modifier.fillMaxWidth(), padding = 14.dp) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            IconBadge(AtIcons.Apps, tone = Tone.Accent)
                            Spacer(Modifier.size(12.dp))
                            Column(Modifier.weight(1f)) {
                                Text(
                                    app.stream,
                                    style = MaterialTheme.typography.titleMedium,
                                    color = colors.text,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    "${app.deviceName.ifBlank { app.deviceId.take(8) }} · última vez ${fmtRelative(app.lastSyncAt)}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = colors.textMuted
                                )
                            }
                            Text(
                                "${app.lastPushed}↑ ${app.lastPulled}↓",
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = FontFamily.Monospace,
                                color = colors.textMuted
                            )
                        }
                    }
                }
            }

            val instances = state.instances.instances
            if (instances.isNotEmpty()) {
                item("instances-header") {
                    SectionHeader(
                        "Instâncias registradas",
                        "${instances.size}",
                        Modifier.padding(top = Spacing.md)
                    )
                }
                item("instances") {
                    AtCard(Modifier.fillMaxWidth(), padding = 0.dp) {
                        instances.forEachIndexed { index, instance ->
                            if (index > 0) CardDivider()
                            Column(Modifier.fillMaxWidth().padding(Spacing.lg)) {
                                Text(
                                    instance.name.ifBlank { instance.instanceId },
                                    style = MaterialTheme.typography.titleSmall,
                                    color = colors.text
                                )
                                Text(
                                    "markers: ${instance.markers.joinToString().ifBlank { "—" }} · " +
                                        instance.deviceId.take(8),
                                    style = MaterialTheme.typography.bodySmall,
                                    fontFamily = FontFamily.Monospace,
                                    color = colors.textMuted
                                )
                            }
                        }
                    }
                }
            }
        } else {
            item("streams-header") {
                SectionHeader(
                    "Streams",
                    "Última replicação por stream",
                    Modifier.padding(top = Spacing.xs)
                )
            }

            val streams = state.status.streams
            if (streams.isEmpty()) {
                item("streams-empty") {
                    AtCard(Modifier.fillMaxWidth()) {
                        EmptyState(
                            icon = AtIcons.Sync,
                            title = "Sem dados de stream",
                            hint = "Os streams aparecem depois da primeira sincronização de um app."
                        )
                    }
                }
            } else {
                items(streams, key = { it.id }) { stream ->
                    AtCard(Modifier.fillMaxWidth(), padding = 14.dp) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            IconBadge(
                                AtIcons.Sync,
                                tone = if (stream.lastOk) Tone.Success else Tone.Warning
                            )
                            Spacer(Modifier.size(12.dp))
                            Column(Modifier.weight(1f)) {
                                Text(
                                    stream.id,
                                    style = MaterialTheme.typography.titleMedium,
                                    color = colors.text
                                )
                                Text(
                                    buildString {
                                        append(if (stream.lastSyncAt > 0) fmtDateTime(stream.lastSyncAt) else "ainda não sincronizou")
                                        if (stream.lastVia.isNotBlank()) {
                                            append(" · ")
                                            append(stream.lastVia)
                                            if (stream.lastTarget.isNotBlank()) append(" → ${stream.lastTarget}")
                                        }
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = colors.textMuted,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis
                                )
                                if (!stream.lastOk && stream.lastError.isNotBlank()) {
                                    Text(
                                        stream.lastError,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = colors.error,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                            StatusPill(
                                if (stream.lastOk) "Ok" else "Erro",
                                if (stream.lastOk) Tone.Success else Tone.Error
                            )
                        }
                    }
                }
            }

            item("replicas") {
                val replicas = state.status.replicas
                Column(Modifier.padding(top = Spacing.sm)) {
                    Text(
                        "Réplicas locais",
                        style = MaterialTheme.typography.titleMedium,
                        color = colors.text
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "notas ${replicas.notes} · eventos ${replicas.events} · timers ${replicas.timers}",
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        color = colors.textMuted
                    )
                }
            }
        }
    }
}
