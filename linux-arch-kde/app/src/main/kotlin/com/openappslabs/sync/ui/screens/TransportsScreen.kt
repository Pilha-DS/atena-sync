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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.openappslabs.sync.ui.LinkDto
import com.openappslabs.sync.ui.SettingsRoute
import com.openappslabs.sync.ui.SyncUiState
import com.openappslabs.sync.ui.TransportUiCatalog
import com.openappslabs.sync.ui.TransportUiEntry
import com.openappslabs.sync.ui.TransportUiStatus
import com.openappslabs.sync.ui.components.AtButton
import com.openappslabs.sync.ui.components.AtCard
import com.openappslabs.sync.ui.components.AtIconButton
import com.openappslabs.sync.ui.components.AtIcons
import com.openappslabs.sync.ui.components.AtTextField
import com.openappslabs.sync.ui.components.CardDivider
import com.openappslabs.sync.ui.components.IconBadge
import com.openappslabs.sync.ui.components.ScreenScaffold
import com.openappslabs.sync.ui.components.SectionHeader
import com.openappslabs.sync.ui.components.SettingRow
import com.openappslabs.sync.ui.components.StatusPill
import com.openappslabs.sync.ui.components.Tone
import com.openappslabs.sync.ui.components.ToggleRow
import com.openappslabs.sync.ui.humanMethod
import com.openappslabs.sync.ui.humanNetwork
import com.openappslabs.sync.ui.humanRate
import com.openappslabs.sync.ui.theme.Atena
import com.openappslabs.sync.ui.theme.Spacing
import com.openappslabs.sync.ui.transportUiStatus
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
                "Os transportes aparecem separados por rede (LAN, AP, Internet, Wi-Fi Direct, Bluetooth) e, " +
                    "dentro de cada rede, pelo modo de conexão (P2P, Cliente/Servidor, HUB). " +
                    "Habilitar não significa conectado: o daemon escolhe a melhor rota disponível para cada dispositivo.",
                style = MaterialTheme.typography.bodySmall,
                color = colors.textMuted
            )
        }

        val transports = state.transports.transports
        if (transports.isEmpty()) {
            item("list") {
                AtCard(Modifier.fillMaxWidth()) {
                    Text(
                        "Carregando transportes…",
                        style = MaterialTheme.typography.bodyMedium,
                        color = colors.textMuted
                    )
                }
            }
        } else {
            TransportUiCatalog.groups.forEach { group ->
                item("group-${group.mediumId}-header") {
                    SectionHeader(
                        group.title,
                        group.description,
                        Modifier.padding(top = Spacing.md)
                    )
                }
                item("group-${group.mediumId}") {
                    AtCard(Modifier.fillMaxWidth(), padding = 0.dp) {
                        group.entries.forEachIndexed { index, entry ->
                            if (index > 0) CardDivider()
                            val dto = entry.toggleId?.let { toggle ->
                                transports.firstOrNull { it.id == toggle }
                            }
                            val links = linksFor(entry, state.status.links)
                            val preferred = state.status.preferredLink
                            val linkInUse = preferred != null &&
                                links.any { it.available && it.id == preferred }
                            val code = transportUiStatus(
                                entry = entry,
                                daemonImplemented = dto?.implemented,
                                enabled = dto?.enabled,
                                available = dto?.available,
                                reason = dto?.reason,
                                hasAvailableLink = links.any { it.available },
                                linkInUse = linkInUse
                            )
                            if (entry.toggleId == null) {
                                InformationalTransportRow(
                                    entry = entry,
                                    statusLabel = TransportUiStatus.label(code),
                                    statusTone = transportTone(code)
                                )
                            } else {
                                val toggleId = entry.toggleId
                                ToggleRow(
                                    title = entry.title,
                                    description = entry.description,
                                    checked = dto?.enabled == true,
                                    onCheckedChange = { state.setTransport(toggleId, it) },
                                    enabled = entry.implemented && (dto?.implemented ?: true) && !state.busy,
                                    icon = transportIcon(entry.id),
                                    statusLabel = TransportUiStatus.label(code),
                                    statusTone = transportTone(code)
                                )
                            }
                        }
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
                                            append(humanMethod(plan.selected))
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

private fun linksFor(entry: TransportUiEntry, links: List<LinkDto>): List<LinkDto> =
    links.filter { entry.matchesLink(it.kind, it.method) }

private fun transportTone(code: String): Tone = when (code) {
    TransportUiStatus.IN_USE, TransportUiStatus.AVAILABLE -> Tone.Accent
    TransportUiStatus.CONNECTED -> Tone.Success
    TransportUiStatus.DISABLED,
    TransportUiStatus.NOT_IMPLEMENTED,
    TransportUiStatus.NOT_AVAILABLE -> Tone.Neutral
    else -> Tone.Warning
}

private fun transportIcon(id: String) = when (id) {
    "lan", "sync_p2p_lan" -> AtIcons.Lan
    "ap_host", "ap_join", "sync_p2p_ap" -> AtIcons.Wifi
    "hub_wifi", "internet_client" -> AtIcons.Server
    "hub_cellular" -> AtIcons.Phone
    "p2p_remote" -> AtIcons.Link
    "wifi_direct" -> AtIcons.Wifi
    "bluetooth" -> AtIcons.Link
    else -> AtIcons.Lan
}

@Composable
private fun InformationalTransportRow(
    entry: TransportUiEntry,
    statusLabel: String,
    statusTone: Tone
) {
    val colors = Atena.colors
    Row(
        Modifier.fillMaxWidth().padding(horizontal = Spacing.lg, vertical = Spacing.md),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Spacing.md)
    ) {
        IconBadge(transportIcon(entry.id), tone = Tone.Neutral, size = 36.dp)
        Column(Modifier.weight(1f)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(entry.title, style = MaterialTheme.typography.titleMedium, color = colors.text)
                StatusPill(statusLabel, statusTone)
            }
            Text(
                entry.description,
                style = MaterialTheme.typography.bodySmall,
                color = colors.textMuted,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}
