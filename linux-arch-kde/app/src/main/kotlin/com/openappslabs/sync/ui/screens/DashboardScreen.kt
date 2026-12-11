/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Atena Sync
 */

package com.openappslabs.sync.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.openappslabs.sync.ui.Destination
import com.openappslabs.sync.ui.SettingsRoute
import com.openappslabs.sync.ui.SyncUiState
import com.openappslabs.sync.ui.SyncHistoryChart
import com.openappslabs.sync.ui.components.AtButton
import com.openappslabs.sync.ui.components.AtCard
import com.openappslabs.sync.ui.components.AtIcons
import com.openappslabs.sync.ui.components.AtIconButton
import com.openappslabs.sync.ui.components.ButtonVariant
import com.openappslabs.sync.ui.components.CardDivider
import com.openappslabs.sync.ui.components.DeviceCard
import com.openappslabs.sync.ui.components.EmptyState
import com.openappslabs.sync.ui.components.IconBadge
import com.openappslabs.sync.ui.components.LabelValue
import com.openappslabs.sync.ui.components.ScreenScaffold
import com.openappslabs.sync.ui.components.SectionHeader
import com.openappslabs.sync.ui.components.StatusPill
import com.openappslabs.sync.ui.components.Tone
import com.openappslabs.sync.ui.fmtRelative
import com.openappslabs.sync.ui.humanLane
import com.openappslabs.sync.ui.humanNetwork
import com.openappslabs.sync.ui.theme.Atena
import com.openappslabs.sync.ui.theme.Spacing
import kotlinx.coroutines.launch

@Composable
fun DashboardScreen(state: SyncUiState) {
    val scope = rememberCoroutineScope()
    val colors = Atena.colors
    val serviceOk = state.daemonOnline
    val paused = state.clipboardState.paused
    val connected = state.connectedPeers.size

    val title = when {
        !serviceOk -> "Serviço indisponível"
        paused -> "Sincronização pausada"
        connected == 0 -> "Sem conexão"
        else -> "Sincronização ativa"
    }
    val hint = when {
        !serviceOk -> "A interface continua funcionando; os dados podem estar desatualizados."
        paused -> "O clipboard está pausado e nada entra nem sai."
        connected == 0 -> "Nenhum dispositivo conectado agora. Abra o outro aparelho na mesma rede."
        else -> "$connected ${if (connected == 1) "dispositivo conectado" else "dispositivos conectados"} neste momento."
    }
    val tone = when {
        !serviceOk -> Tone.Error
        paused || connected == 0 -> Tone.Warning
        else -> Tone.Success
    }

    ScreenScaffold(
        title = "Início",
        subtitle = state.status.deviceName.ifBlank { "este dispositivo" } +
            " · v${state.status.version.ifBlank { "—" }}",
        actions = {
            AtIconButton(AtIcons.Refresh, "Atualizar agora", onClick = { scope.launch { state.refresh() } })
            AtIconButton(
                AtIcons.Settings,
                "Abrir ajustes",
                onClick = { state.open(Destination.Settings) }
            )
        }
    ) {
        item("hero") {
            AtCard(
                Modifier.fillMaxWidth(),
                padding = 18.dp,
                containerColor = colors.surface,
                borderColor = colors.primary.copy(alpha = if (tone == Tone.Success) 0.32f else 0.18f)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconBadge(AtIcons.Sync, tone = tone, size = 44.dp)
                    Spacer(Modifier.size(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(
                            title,
                            style = MaterialTheme.typography.titleLarge,
                            color = colors.text,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(hint, style = MaterialTheme.typography.bodySmall, color = colors.textMuted)
                    }
                    StatusPill(
                        when {
                            !serviceOk -> "Offline"
                            paused -> "Pausada"
                            connected == 0 -> "Aguardando"
                            else -> "Ativa"
                        },
                        tone
                    )
                }
                Spacer(Modifier.height(14.dp))
                CardDivider()
                Spacer(Modifier.height(12.dp))
                BoxWithConstraints(Modifier.fillMaxWidth()) {
                    val narrow = maxWidth < 560.dp
                    if (narrow) {
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                                LabelValue("Serviço local", if (serviceOk) "Em execução" else "Indisponível")
                                LabelValue("Rede", humanNetwork(state.status.network))
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                                LabelValue("Transporte", state.primaryLink?.let { humanLane(it.kind) } ?: "—")
                                LabelValue("Última sincronização", fmtRelative(state.lastSyncAt))
                            }
                        }
                    } else {
                        Row(horizontalArrangement = Arrangement.spacedBy(28.dp)) {
                            LabelValue("Serviço local", if (serviceOk) "Em execução" else "Indisponível")
                            LabelValue("Rede", humanNetwork(state.status.network))
                            LabelValue("Transporte", state.primaryLink?.let { humanLane(it.kind) } ?: "—")
                            LabelValue("Última sincronização", fmtRelative(state.lastSyncAt))
                        }
                    }
                }
                if (!serviceOk) {
                    Spacer(Modifier.height(Spacing.sm))
                    AtButton(
                        "Reiniciar daemon",
                        { state.restartDaemon() },
                        Modifier.fillMaxWidth(),
                        enabled = !state.busy,
                        variant = ButtonVariant.Secondary,
                        icon = AtIcons.Power
                    )
                }
            }
        }

        item("summary") {
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                val narrow = maxWidth < 640.dp
                if (narrow) {
                    Column(verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                        Row(horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                            SummaryCard(
                                "Conectados",
                                "$connected",
                                AtIcons.Link,
                                if (connected > 0) Tone.Success else Tone.Neutral,
                                Modifier.weight(1f)
                            ) { state.open(Destination.Devices) }
                            SummaryCard(
                                "Vinculados",
                                "${state.pair.pairedDevices.size}",
                                AtIcons.Devices,
                                Tone.Neutral,
                                Modifier.weight(1f)
                            ) { state.open(Destination.Devices) }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                            SummaryCard(
                                "Solicitações",
                                "${state.pendingRequestCount}",
                                AtIcons.Shield,
                                if (state.pendingRequestCount > 0) Tone.Warning else Tone.Neutral,
                                Modifier.weight(1f)
                            ) {
                                state.open(Destination.Devices)
                                state.devicesRoute = com.openappslabs.sync.ui.DevicesRoute.Requests
                            }
                            SummaryCard(
                                "Clipboard",
                                if (state.clipboardState.enabled) "${state.clipboardState.items}" else "—",
                                AtIcons.Clipboard,
                                Tone.Neutral,
                                Modifier.weight(1f)
                            ) { state.open(Destination.Clipboard) }
                        }
                    }
                } else {
                    Row(horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                        SummaryCard(
                            "Dispositivos conectados",
                            "$connected",
                            AtIcons.Link,
                            if (connected > 0) Tone.Success else Tone.Neutral,
                            Modifier.weight(1f)
                        ) { state.open(Destination.Devices) }
                        SummaryCard(
                            "Dispositivos vinculados",
                            "${state.pair.pairedDevices.size}",
                            AtIcons.Devices,
                            Tone.Neutral,
                            Modifier.weight(1f)
                        ) { state.open(Destination.Devices) }
                        SummaryCard(
                            "Solicitações pendentes",
                            "${state.pendingRequestCount}",
                            AtIcons.Shield,
                            if (state.pendingRequestCount > 0) Tone.Warning else Tone.Neutral,
                            Modifier.weight(1f)
                        ) {
                            state.open(Destination.Devices)
                            state.devicesRoute = com.openappslabs.sync.ui.DevicesRoute.Requests
                        }
                        SummaryCard(
                            "Itens no clipboard",
                            if (state.clipboardState.enabled) "${state.clipboardState.items}" else "—",
                            AtIcons.Clipboard,
                            Tone.Neutral,
                            Modifier.weight(1f)
                        ) { state.open(Destination.Clipboard) }
                    }
                }
            }
        }

        item("connections-header") {
            SectionHeader(
                "Conexões ativas",
                if (connected == 0) "Nenhuma conexão agora" else "Toque em um dispositivo para ver os detalhes",
                Modifier.padding(top = Spacing.sm)
            )
        }

        val online = state.connectedPeers
        if (online.isEmpty()) {
            item("connections-empty") {
                EmptyState(
                    icon = AtIcons.Lan,
                    title = "Nenhum dispositivo conectado",
                    hint = "Abra o outro aparelho com o Atena Sync na mesma rede, ou vincule um novo dispositivo.",
                    action = { AtButton("Vincular dispositivo", { state.pairingOpen = true }, icon = AtIcons.Plus) }
                )
            }
        } else {
            items(online, key = { it.deviceId }) { peer ->
                DeviceCard(
                    peer = peer,
                    link = state.linkFor(peer.deviceId),
                    online = true,
                    onClick = { state.openDevice(peer.deviceId) }
                )
            }
        }

        item("actions-header") {
            SectionHeader("Ações rápidas", modifier = Modifier.padding(top = Spacing.sm))
        }

        item("actions") {
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                val narrow = maxWidth < 640.dp
                if (narrow) {
                    Column(verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                        AtButton(
                            "Vincular dispositivo",
                            { state.pairingOpen = true },
                            Modifier.fillMaxWidth(),
                            icon = AtIcons.Plus
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                            AtButton(
                                "Abrir clipboard",
                                { state.open(Destination.Clipboard) },
                                Modifier.weight(1f),
                                variant = ButtonVariant.Secondary,
                                icon = AtIcons.Clipboard
                            )
                            AtButton(
                                "Enviar clipboard",
                                { state.sendSystemClipboard() },
                                Modifier.weight(1f),
                                variant = ButtonVariant.Secondary,
                                icon = AtIcons.Send,
                                enabled = state.clipboardState.enabled && !state.busy
                            )
                        }
                        AtButton(
                            "Gerenciar conexões",
                            { state.open(Destination.Devices) },
                            Modifier.fillMaxWidth(),
                            variant = ButtonVariant.Secondary,
                            icon = AtIcons.Devices
                        )
                        AtButton(
                            "Reiniciar daemon",
                            { state.restartDaemon() },
                            Modifier.fillMaxWidth(),
                            enabled = !state.busy,
                            variant = ButtonVariant.Secondary,
                            icon = AtIcons.Power
                        )
                    }
                } else {
                    Row(horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                        AtButton("Vincular dispositivo", { state.pairingOpen = true }, icon = AtIcons.Plus)
                        AtButton(
                            "Abrir clipboard",
                            { state.open(Destination.Clipboard) },
                            variant = ButtonVariant.Secondary,
                            icon = AtIcons.Clipboard
                        )
                        AtButton(
                            "Enviar clipboard atual",
                            { state.sendSystemClipboard() },
                            variant = ButtonVariant.Secondary,
                            icon = AtIcons.Send,
                            enabled = state.clipboardState.enabled && !state.busy
                        )
                        AtButton(
                            "Gerenciar conexões",
                            { state.open(Destination.Devices) },
                            variant = ButtonVariant.Secondary,
                            icon = AtIcons.Devices
                        )
                        AtButton(
                            "Reiniciar daemon",
                            { state.restartDaemon() },
                            variant = ButtonVariant.Secondary,
                            enabled = !state.busy,
                            icon = AtIcons.Power
                        )
                    }
                }
            }
        }

        item("activity") {
            AtCard(Modifier.fillMaxWidth(), padding = 14.dp) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            "Atividade de sincronização",
                            style = MaterialTheme.typography.titleMedium,
                            color = colors.text
                        )
                        Text(
                            "Amostras desde o início do daemon",
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.textMuted
                        )
                    }
                    StatusPill("${state.history.samples.size} amostras", Tone.Neutral)
                }
                Spacer(Modifier.height(Spacing.sm))
                SyncHistoryChart(
                    samples = state.history.samples,
                    modifier = Modifier.fillMaxWidth().height(170.dp)
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    "jotter · agenda · agenda-timers",
                    style = MaterialTheme.typography.labelSmall,
                    color = colors.textMuted
                )
            }
        }

        item("footer") {
            Text(
                "Ajustes de transporte, rede privada e diagnóstico ficam em Ajustes.",
                style = MaterialTheme.typography.bodySmall,
                color = colors.textMuted,
                modifier = Modifier.padding(top = Spacing.xs)
            )
        }
    }
}

@Composable
private fun SummaryCard(
    label: String,
    value: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    tone: Tone,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    val colors = Atena.colors
    AtCard(modifier, padding = 14.dp, onClick = onClick) {
        IconBadge(icon, tone = tone, size = 32.dp)
        Spacer(Modifier.height(10.dp))
        Text(
            value,
            style = MaterialTheme.typography.headlineSmall,
            color = colors.text
        )
        Text(
            label,
            style = MaterialTheme.typography.bodySmall,
            color = colors.textMuted,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis
        )
    }
}
