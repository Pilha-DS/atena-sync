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
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.openappslabs.sync.ui.DevicesRoute
import com.openappslabs.sync.ui.PeerDto
import com.openappslabs.sync.ui.SettingsRoute
import com.openappslabs.sync.ui.SyncUiState
import com.openappslabs.sync.ui.components.AtButton
import com.openappslabs.sync.ui.components.AtCard
import com.openappslabs.sync.ui.components.AtIcons
import com.openappslabs.sync.ui.components.AtIconButton
import com.openappslabs.sync.ui.components.ButtonVariant
import com.openappslabs.sync.ui.components.CardDivider
import com.openappslabs.sync.ui.components.DeviceCard
import com.openappslabs.sync.ui.components.EmptyState
import com.openappslabs.sync.ui.components.IconBadge
import com.openappslabs.sync.ui.components.KeyValueRow
import com.openappslabs.sync.ui.components.ScreenScaffold
import com.openappslabs.sync.ui.components.SectionHeader
import com.openappslabs.sync.ui.components.SettingRow
import com.openappslabs.sync.ui.components.StatusPill
import com.openappslabs.sync.ui.components.Tone
import com.openappslabs.sync.ui.deviceIcon
import com.openappslabs.sync.ui.deviceKindLabel
import com.openappslabs.sync.ui.fmtDateTime
import com.openappslabs.sync.ui.fmtRelative
import com.openappslabs.sync.ui.humanBytes
import com.openappslabs.sync.ui.humanLane
import com.openappslabs.sync.ui.humanLatency
import com.openappslabs.sync.ui.humanMethod
import com.openappslabs.sync.ui.humanRate
import com.openappslabs.sync.ui.theme.Atena
import com.openappslabs.sync.ui.theme.Spacing

@Composable
fun DevicesScreen(state: SyncUiState) {
    when (state.devicesRoute) {
        DevicesRoute.List -> DevicesList(state)
        DevicesRoute.Requests -> DevicesRequests(state)
        DevicesRoute.Detail -> DeviceDetail(state)
    }
}

@Composable
private fun DevicesList(state: SyncUiState) {
    val colors = Atena.colors
    ScreenScaffold(
        title = "Dispositivos",
        subtitle = "Vinculados, disponíveis na rede e pareamento",
        actions = {
            AtIconButton(
                AtIcons.Shield,
                "Solicitações de pareamento",
                onClick = { state.devicesRoute = DevicesRoute.Requests },
                badge = state.pendingRequestCount
            )
            AtButton(
                "Vincular",
                { state.pairingOpen = true },
                icon = AtIcons.Plus
            )
        }
    ) {
        item("linked-header") {
            SectionHeader(
                "Dispositivos vinculados",
                "Os detalhes técnicos ficam dentro de cada dispositivo",
                Modifier.padding(top = Spacing.xs)
            )
        }

        if (state.pair.pairedDevices.isEmpty()) {
            item("linked-empty") {
                AtCard(Modifier.fillMaxWidth()) {
                    EmptyState(
                        icon = AtIcons.Devices,
                        title = "Nenhum dispositivo vinculado",
                        hint = "Vincule o outro aparelho para começar a sincronizar.",
                        action = { AtButton("Vincular dispositivo", { state.pairingOpen = true }, icon = AtIcons.Plus) }
                    )
                }
            }
        } else {
            items(state.pair.pairedDevices, key = { it.deviceId }) { peer ->
                DeviceCard(
                    peer = peer,
                    link = state.linkFor(peer.deviceId),
                    online = state.isOnline(peer.deviceId),
                    onClick = { state.openDevice(peer.deviceId) }
                )
            }
        }

        item("nearby-header") {
            SectionHeader(
                "Dispositivos disponíveis",
                "Na mesma Wi-Fi ou na rede privada",
                Modifier.padding(top = Spacing.md)
            )
        }

        val nearby = state.pair.nearby.filter { !it.paired }
        if (nearby.isEmpty()) {
            item("nearby-empty") {
                Text(
                    "Nenhum dispositivo visível agora. O outro aparelho precisa estar com o Atena Sync aberto e na mesma rede " +
                        "(não use rede de convidados ou VLAN isolada).",
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.textMuted
                )
            }
        } else {
            items(nearby, key = { "nearby-${it.deviceId}" }) { peer ->
                NearbyRow(peer) { state.linkDevice(peer.deviceId) }
            }
        }

        item("private-network") {
            AtCard(Modifier.fillMaxWidth().padding(top = Spacing.md), padding = 0.dp) {
                SettingRow(
                    icon = AtIcons.Wifi,
                    title = "Rede privada — conexão automática",
                    description = "Sem digitar senha: o daemon usa credenciais derivadas do pareamento.",
                    onClick = { state.openSettings(SettingsRoute.PrivateNetwork) }
                )
            }
        }
    }
}

@Composable
private fun NearbyRow(peer: PeerDto, onPair: () -> Unit) {
    val colors = Atena.colors
    AtCard(Modifier.fillMaxWidth(), padding = 14.dp) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconBadge(deviceIcon(peer.deviceName.ifBlank { peer.deviceId }), tone = Tone.Neutral)
            Spacer(Modifier.size(12.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    peer.deviceName.ifBlank { peer.deviceId.take(8) },
                    style = MaterialTheme.typography.titleMedium,
                    color = colors.text,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    "${deviceKindLabel(peer.deviceName)} · visível em ${peer.host}:${peer.port}",
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.textMuted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Spacer(Modifier.size(Spacing.sm))
            AtButton("Pedir pareamento", onPair, variant = ButtonVariant.Secondary)
        }
    }
}

@Composable
private fun DevicesRequests(state: SyncUiState) {
    val colors = Atena.colors
    ScreenScaffold(
        title = "Solicitações de pareamento",
        subtitle = "Recebidas e enviadas",
        onBack = { state.devicesRoute = DevicesRoute.List }
    ) {
        item("received-header") { SectionHeader("Recebidas", modifier = Modifier.padding(top = Spacing.xs)) }
        if (state.pair.inbox.isEmpty()) {
            item("received-empty") {
                AtCard(Modifier.fillMaxWidth()) {
                    EmptyState(
                        icon = AtIcons.Check,
                        title = "Nenhuma solicitação recebida",
                        hint = "Quando outro aparelho pedir pareamento, ele aparece aqui."
                    )
                }
            }
        } else {
            items(state.pair.inbox, key = { "in-${it.fromDeviceId}" }) { offer ->
                AtCard(Modifier.fillMaxWidth(), padding = 14.dp) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        IconBadge(deviceIcon(offer.fromDeviceName), tone = Tone.Accent)
                        Spacer(Modifier.size(12.dp))
                        Column(Modifier.weight(1f)) {
                            Text(
                                offer.fromDeviceName.ifBlank { offer.fromDeviceId.take(8) },
                                style = MaterialTheme.typography.titleMedium,
                                color = colors.text
                            )
                            Text(
                                "Quer vincular · ${fmtDateTime(offer.at)}",
                                style = MaterialTheme.typography.bodySmall,
                                color = colors.textMuted
                            )
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                            AtButton("Aceitar", { state.acceptOffer(offer.fromDeviceId) }, enabled = !state.busy)
                            AtButton(
                                "Recusar",
                                { state.rejectOffer(offer.fromDeviceId) },
                                variant = ButtonVariant.Secondary,
                                enabled = !state.busy
                            )
                        }
                    }
                }
            }
        }

        item("sent-header") { SectionHeader("Enviadas", modifier = Modifier.padding(top = Spacing.md)) }
        if (state.pair.outgoing.isEmpty()) {
            item("sent-empty") {
                AtCard(Modifier.fillMaxWidth(), padding = 14.dp) {
                    Text(
                        "Nenhuma solicitação aguardando aceite.",
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.textMuted
                    )
                }
            }
        } else {
            items(state.pair.outgoing, key = { "out-${it.fromDeviceId}" }) { offer ->
                AtCard(Modifier.fillMaxWidth(), padding = 14.dp) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        IconBadge(AtIcons.Link, tone = Tone.Warning)
                        Spacer(Modifier.size(12.dp))
                        Column(Modifier.weight(1f)) {
                            Text(
                                offer.fromDeviceName.ifBlank { offer.fromDeviceId.take(8) },
                                style = MaterialTheme.typography.titleMedium,
                                color = colors.text
                            )
                            Text(
                                "Aguardando aceite · ${fmtDateTime(offer.at)}",
                                style = MaterialTheme.typography.bodySmall,
                                color = colors.textMuted
                            )
                        }
                        StatusPill("Aguardando", Tone.Warning)
                    }
                }
            }
            item("sent-note") {
                Text(
                    "Cancelar uma solicitação enviada ainda não é suportado pelo daemon.",
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.textMuted
                )
            }
        }
    }
}

@Composable
private fun DeviceDetail(state: SyncUiState) {
    val colors = Atena.colors
    val peer = state.selectedPeer
    if (peer == null) {
        ScreenScaffold(
            title = "Dispositivo",
            onBack = { state.devicesRoute = DevicesRoute.List }
        ) {
            item("missing") {
                Text("Dispositivo não encontrado.", color = colors.textMuted, style = MaterialTheme.typography.bodyMedium)
            }
        }
        return
    }
    val link = state.linkFor(peer.deviceId)
    val online = link?.available == true
    val plan = state.plans.plans.firstOrNull { it.deviceId == peer.deviceId }
    val choice = plan?.candidates?.firstOrNull { it.method == plan.selected }
    val outbound = link?.directions?.outbound
    val inbound = link?.directions?.inbound

    ScreenScaffold(
        title = peer.deviceName.ifBlank { peer.deviceId.take(8) },
        subtitle = "${deviceKindLabel(peer.deviceName)} · ${if (online) "conectado" else "offline"}",
        onBack = { state.devicesRoute = DevicesRoute.List },
        actions = {
            AtButton(
                "Pedir pareamento",
                { state.linkDevice(peer.deviceId) },
                variant = ButtonVariant.Secondary,
                icon = AtIcons.Link,
                enabled = !state.busy
            )
        }
    ) {
        item("head") {
            AtCard(
                Modifier.fillMaxWidth(),
                padding = 18.dp,
                borderColor = if (online) colors.success.copy(alpha = 0.35f) else colors.border
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconBadge(
                        deviceIcon(peer.deviceName.ifBlank { peer.deviceId }),
                        tone = if (online) Tone.Success else Tone.Neutral,
                        size = 46.dp
                    )
                    Spacer(Modifier.size(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(
                            peer.deviceName.ifBlank { peer.deviceId.take(8) },
                            style = MaterialTheme.typography.titleLarge,
                            color = colors.text
                        )
                        Text(
                            if (online) {
                                "Conectado via ${link?.let { humanLane(it) } ?: "—"}"
                            } else {
                                "Offline — o outro aparelho não está alcançável agora"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.textMuted
                        )
                    }
                    StatusPill(if (online) "Conectado" else "Offline", if (online) Tone.Success else Tone.Neutral)
                }
                if (online && link?.directions != null) {
                    Spacer(Modifier.height(14.dp))
                    CardDivider()
                    Spacer(Modifier.height(12.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(24.dp)) {
                        Column {
                            Text("Envio", style = MaterialTheme.typography.labelSmall, color = colors.textMuted)
                            Text(
                                "→ ${humanRate(outbound?.bytesPerSec ?: 0.0)}",
                                style = MaterialTheme.typography.titleSmall,
                                color = colors.text
                            )
                            Text(
                                "latência ${humanLatency(outbound?.latencyMs)}",
                                style = MaterialTheme.typography.bodySmall,
                                color = colors.textMuted
                            )
                        }
                        Column {
                            Text("Recebimento", style = MaterialTheme.typography.labelSmall, color = colors.textMuted)
                            Text(
                                "← ${humanRate(inbound?.bytesPerSec ?: 0.0)}",
                                style = MaterialTheme.typography.titleSmall,
                                color = colors.text
                            )
                            Text(
                                "latência ${humanLatency(inbound?.latencyMs)}",
                                style = MaterialTheme.typography.bodySmall,
                                color = colors.textMuted
                            )
                        }
                    }
                }
            }
        }

        item("tech-header") { SectionHeader("Detalhes técnicos", modifier = Modifier.padding(top = Spacing.xs)) }

        item("tech") {
            AtCard(Modifier.fillMaxWidth(), padding = Spacing.lg) {
                KeyValueRow("Identificador", peer.deviceId.ifBlank { "—" }, mono = true)
                KeyValueRow("Endereço IP", peer.host.ifBlank { "—" }, mono = true)
                KeyValueRow("Porta", if (peer.port > 0) "${peer.port}" else "—", mono = true)
                KeyValueRow(
                    "Transporte",
                    link?.let { humanLane(it) } ?: "—"
                )
                KeyValueRow("Método", plan?.selected?.let { humanMethod(it) } ?: "—")
                KeyValueRow("Interface", choice?.interfaceName?.ifBlank { "—" } ?: "—", mono = true)
                KeyValueRow("Latência ida", humanLatency(outbound?.latencyMs))
                KeyValueRow("Latência volta", humanLatency(inbound?.latencyMs))
                KeyValueRow("Velocidade de envio", humanRate(outbound?.bytesPerSec ?: 0.0))
                KeyValueRow("Velocidade de recebimento", humanRate(inbound?.bytesPerSec ?: 0.0))
                KeyValueRow("Dados enviados", humanBytes(outbound?.bytes ?: 0L))
                KeyValueRow("Dados recebidos", humanBytes(inbound?.bytes ?: 0L))
                KeyValueRow("Itens enviados", "${outbound?.items ?: 0}")
                KeyValueRow("Itens recebidos", "${inbound?.items ?: 0}")
                KeyValueRow("Falhas", "${(outbound?.failures ?: 0) + (inbound?.failures ?: 0)}")
                KeyValueRow("Visto por último", fmtRelative(peer.lastSeenAt))
            }
        }

        item("unsupported") {
            AtCard(Modifier.fillMaxWidth(), padding = Spacing.lg) {
                Text(
                    "Desconectar, reconectar e remover vínculo",
                    style = MaterialTheme.typography.titleMedium,
                    color = colors.text
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    "O daemon ainda não expõe essas ações por dispositivo. Enquanto isso, o vínculo continua " +
                        "válido mesmo com o aparelho offline, e o pareamento pode ser pedido novamente pelos " +
                        "botões acima.",
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.textMuted
                )
            }
        }
    }
}
