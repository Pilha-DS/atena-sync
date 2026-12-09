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
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import com.openappslabs.sync.ui.SettingsRoute
import com.openappslabs.sync.ui.SyncUiState
import com.openappslabs.sync.ui.TransportDto
import com.openappslabs.sync.ui.components.AtButton
import com.openappslabs.sync.ui.components.AtCard
import com.openappslabs.sync.ui.components.AtIconButton
import com.openappslabs.sync.ui.components.AtIcons
import com.openappslabs.sync.ui.components.AtTextField
import com.openappslabs.sync.ui.components.CardDivider
import com.openappslabs.sync.ui.components.ScreenScaffold
import com.openappslabs.sync.ui.components.SectionHeader
import com.openappslabs.sync.ui.components.SettingRow
import com.openappslabs.sync.ui.components.StatusPill
import com.openappslabs.sync.ui.components.Tone
import com.openappslabs.sync.ui.components.ToggleRow
import com.openappslabs.sync.ui.humanNetwork
import com.openappslabs.sync.ui.humanRate
import com.openappslabs.sync.ui.humanReason
import com.openappslabs.sync.ui.humanTransport
import com.openappslabs.sync.ui.transportDescription
import com.openappslabs.sync.ui.theme.Atena
import com.openappslabs.sync.ui.theme.Spacing
import kotlinx.coroutines.launch

@Composable
fun TransportsScreen(state: SyncUiState) {
    val colors = Atena.colors
    val hub = state.hub
    val scope = rememberCoroutineScope()
    ScreenScaffold(
        title = "Transportes",
        subtitle = "Rede atual: ${humanNetwork(state.transports.network.ifBlank { state.status.network })}",
        onBack = { state.settingsRoute = SettingsRoute.Root },
        actions = {
            AtIconButton(AtIcons.Refresh, "Atualizar agora", onClick = { scope.launch { state.refresh() } })
        }
    ) {
        item("intro") {
            Text(
                "Habilitar um transporte não significa que ele está conectado: o daemon escolhe a melhor rota " +
                    "disponível para cada dispositivo. Prioridades e pesos não são alterados por esta tela.",
                style = MaterialTheme.typography.bodySmall,
                color = colors.textMuted
            )
        }

        item("list") {
            AtCard(Modifier.fillMaxWidth(), padding = 0.dp) {
                val transports = state.transports.transports
                if (transports.isEmpty()) {
                    Text(
                        "Carregando transportes…",
                        style = MaterialTheme.typography.bodyMedium,
                        color = colors.textMuted,
                        modifier = Modifier.padding(Spacing.lg)
                    )
                } else {
                    transports.forEachIndexed { index, transport ->
                        if (index > 0) CardDivider()
                        val (label, tone) = transportStatus(transport)
                        ToggleRow(
                            title = humanTransport(transport.id),
                            description = buildString {
                                append(transportDescription(transport.id))
                                if (transport.enabled && !transport.available && transport.implemented) {
                                    append(" · ")
                                    append(humanReason(transport.reason))
                                }
                            },
                            checked = transport.enabled,
                            onCheckedChange = { state.setTransport(transport.id, it) },
                            enabled = transport.implemented && !state.busy,
                            icon = transportIcon(transport.id),
                            statusLabel = label,
                            statusTone = tone
                        )
                    }
                }
            }
        }

        item("hub-header") {
            SectionHeader(
                "Hub (fallback de internet)",
                "Usado quando a rede local não alcança o outro aparelho",
                Modifier.padding(top = Spacing.md)
            )
        }

        item("hub") {
            AtCard(Modifier.fillMaxWidth()) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    StatusPill(
                        if (hub.configured) "Configurado" else "Não configurado",
                        if (hub.configured) Tone.Success else Tone.Neutral
                    )
                }
                Spacer(Modifier.height(Spacing.md))
                AtTextField(
                    value = state.hubUrlDraft,
                    onValueChange = { state.hubUrlDraft = it },
                    label = "URL do hub",
                    placeholder = "https://…",
                    mono = true
                )
                Spacer(Modifier.height(Spacing.md))
                AtTextField(
                    value = state.hubTokenDraft,
                    onValueChange = { state.hubTokenDraft = it },
                    label = "Token do hub",
                    placeholder = "Token de acesso ao hub",
                    mono = true,
                    secret = true
                )
                Spacer(Modifier.height(Spacing.md))
                Row(horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                    AtButton("Salvar hub", { state.applyHub() }, enabled = !state.busy)
                }
                Spacer(Modifier.height(Spacing.sm))
                Text(
                    "O token do hub é um segredo e não aparece no diagnóstico. Deixe em branco para limpar a configuração.",
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.textMuted
                )
            }
        }

        item("routes-header") {
            SectionHeader(
                "Rotas por dispositivo",
                "Decisão de transporte calculada pelo daemon",
                Modifier.padding(top = Spacing.md)
            )
        }

        item("routes") {
            AtCard(Modifier.fillMaxWidth(), padding = 0.dp) {
                SettingRow(
                    icon = AtIcons.Gauge,
                    title = if (state.routeDetailsOpen) "Ocultar detalhes das rotas" else "Ver detalhes das rotas",
                    description = "${state.plans.plans.size} dispositivos avaliados",
                    onClick = { state.routeDetailsOpen = !state.routeDetailsOpen }
                )
                if (state.routeDetailsOpen) {
                    CardDivider()
                    val plans = state.plans.plans
                    if (plans.isEmpty()) {
                        Text(
                            "Nenhuma decisão registrada ainda.",
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.textMuted,
                            modifier = Modifier.padding(Spacing.lg)
                        )
                    } else {
                        Column(Modifier.padding(Spacing.lg), verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                            plans.forEach { plan ->
                                val choice = plan.candidates.firstOrNull { it.method == plan.selected }
                                val device = state.pair.pairedDevices
                                    .firstOrNull { it.deviceId == plan.deviceId }
                                    ?.deviceName
                                    ?.ifBlank { plan.deviceId.take(8) }
                                    ?: plan.deviceId.take(8)
                                Text(
                                    device,
                                    style = MaterialTheme.typography.titleSmall,
                                    color = colors.text
                                )
                                Text(
                                    buildString {
                                        if (plan.selected != null) {
                                            append("Rota: ")
                                            append(plan.selected)
                                            choice?.label?.takeIf { it.isNotBlank() }?.let { append(" · $it") }
                                            choice?.interfaceName?.takeIf { it.isNotBlank() }?.let { append(" · $it") }
                                            choice?.latencyMs?.let { append(" · $it ms") }
                                            choice?.rateBytesPerSec?.takeIf { it > 1.0 }?.let {
                                                append(" · ${humanRate(it)}")
                                            }
                                            plan.holdReason?.let { append(" · $it") }
                                        } else {
                                            append("Sem rota: ")
                                            append(
                                                plan.candidates.firstOrNull()?.blockers?.firstOrNull()
                                                    ?: "no_lane"
                                            )
                                        }
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    fontFamily = FontFamily.Monospace,
                                    color = colors.textMuted
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun transportStatus(transport: TransportDto): Pair<String, Tone> = when {
    !transport.implemented -> "Não implementado" to Tone.Neutral
    !transport.enabled -> "Desabilitado" to Tone.Neutral
    transport.available -> "Disponível" to Tone.Success
    else -> "Indisponível" to Tone.Warning
}

private fun transportIcon(id: String) = when (id) {
    "lan" -> AtIcons.Lan
    "ap_host", "ap_join" -> AtIcons.Wifi
    "hub_wifi" -> AtIcons.Server
    "hub_cellular" -> AtIcons.Phone
    "p2p_remote" -> AtIcons.Link
    "wifi_direct" -> AtIcons.Wifi
    "bluetooth" -> AtIcons.Link
    else -> AtIcons.Lan
}
