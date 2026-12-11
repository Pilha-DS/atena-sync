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
import com.openappslabs.sync.ui.components.AtButton
import com.openappslabs.sync.ui.components.AtCard
import com.openappslabs.sync.ui.components.AtIcons
import com.openappslabs.sync.ui.components.AtIconButton
import com.openappslabs.sync.ui.components.ButtonVariant
import com.openappslabs.sync.ui.components.CardDivider
import com.openappslabs.sync.ui.components.EmptyState
import com.openappslabs.sync.ui.components.IconBadge
import com.openappslabs.sync.ui.components.KeyValueRow
import com.openappslabs.sync.ui.components.ScreenScaffold
import com.openappslabs.sync.ui.components.SectionHeader
import com.openappslabs.sync.ui.components.StatusPill
import com.openappslabs.sync.ui.components.Tone
import com.openappslabs.sync.ui.fmtRelative
import com.openappslabs.sync.ui.humanLane
import com.openappslabs.sync.ui.humanNetwork
import com.openappslabs.sync.ui.humanTransport
import com.openappslabs.sync.ui.theme.Atena
import com.openappslabs.sync.ui.theme.Spacing
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun LocalServiceScreen(state: SyncUiState) {
    val colors = Atena.colors
    val scope = rememberCoroutineScope()
    ScreenScaffold(
        title = "Serviço local",
        subtitle = "O daemon roda separado da interface",
        onBack = { state.settingsRoute = SettingsRoute.Root },
        actions = {
            AtIconButton(AtIcons.Refresh, "Atualizar agora", onClick = { scope.launch { state.refresh() } })
        }
    ) {
        item("state") {
            AtCard(
                Modifier.fillMaxWidth(),
                padding = 18.dp,
                borderColor = if (state.daemonOnline) colors.success.copy(alpha = 0.3f) else colors.error.copy(alpha = 0.3f)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconBadge(
                        AtIcons.Server,
                        tone = if (state.daemonOnline) Tone.Success else Tone.Error,
                        size = 44.dp
                    )
                    Spacer(Modifier.size(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(
                            if (state.daemonOnline) "Daemon em execução" else "Daemon indisponível",
                            style = MaterialTheme.typography.titleLarge,
                            color = colors.text
                        )
                        Text(
                            if (state.daemonOnline) {
                                "Interface e daemon estão se falando agora"
                            } else {
                                "A interface continua utilizável com os dados que já tem"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.textMuted
                        )
                    }
                    StatusPill(
                        if (state.daemonOnline) "Online" else "Offline",
                        if (state.daemonOnline) Tone.Success else Tone.Error
                    )
                }
            }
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

        item("info") {
            AtCard(Modifier.fillMaxWidth()) {
                KeyValueRow("Nome do serviço", state.status.name.ifBlank { "atena-sync" }, mono = true)
                KeyValueRow("Versão do daemon", state.status.version.ifBlank { "—" })
                KeyValueRow("Versão da interface", APP_VERSION)
                KeyValueRow("Identificador", state.status.deviceId.ifBlank { "—" }, mono = true)
                KeyValueRow("Nome do dispositivo", state.status.deviceName.ifBlank { "—" })
                KeyValueRow("Porta local (apps)", "${state.status.loopbackPort}", mono = true)
                KeyValueRow("Porta na rede (peers)", "${state.status.lanPort}", mono = true)
                KeyValueRow("Rede atual", humanNetwork(state.status.network))
                KeyValueRow("Última resposta do daemon", fmtRelative(state.status.serverTime))
                KeyValueRow("Comunicação", "Loopback 127.0.0.1 · HTTP local", mono = true)
            }
        }

        item("note") {
            Column {
                Text(
                    "Reiniciar encerra o daemon atual e sobe de novo pelo systemd (quando ele supervisiona " +
                        "o serviço) ou pelo launcher instalado. A interface continua aberta e volta a " +
                        "conversar com ele sozinha.",
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.textMuted
                )
                Spacer(Modifier.height(Spacing.sm))
                Text(
                    "Use quando o daemon parar de responder, ficar preso ou perder a descoberta da rede. " +
                        "O painel é atualizado automaticamente a cada poucos segundos.",
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.textMuted
                )
            }
        }
    }
}

@Composable
fun DiagnosticsScreen(state: SyncUiState) {
    val colors = Atena.colors
    val enabled = state.transports.transports.filter { it.enabled }
    val available = state.transports.transports.filter { it.enabled && it.available }
    val links = state.status.links

    ScreenScaffold(
        title = "Diagnóstico",
        subtitle = "Tudo que o daemon expõe, sem tokens",
        onBack = { state.settingsRoute = SettingsRoute.Root }
    ) {
        item("summary") {
            AtCard(Modifier.fillMaxWidth()) {
                StatusPill(
                    if (state.daemonOnline) "Coleta disponível" else "Coleta limitada",
                    if (state.daemonOnline) Tone.Success else Tone.Warning
                )
                Spacer(Modifier.height(Spacing.sm))
                Text(
                    if (state.daemonOnline) {
                        "Os valores abaixo vêm do daemon neste momento."
                    } else {
                        "O daemon não respondeu: os valores podem ser antigos. Nada aqui é inventado."
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.textMuted
                )
            }
        }

        item("network") {
            SectionHeader("Rede e transportes", modifier = Modifier.padding(top = Spacing.xs))
            Spacer(Modifier.height(Spacing.sm))
            AtCard(Modifier.fillMaxWidth()) {
                KeyValueRow("Rede atual", humanNetwork(state.transports.network.ifBlank { state.status.network }))
                KeyValueRow("Transportes habilitados", "${enabled.size}")
                KeyValueRow(
                    "Disponíveis agora",
                    available.joinToString { humanTransport(it.id) }.ifBlank { "—" }
                )
                KeyValueRow(
                    "Habilitados",
                    enabled.joinToString { humanTransport(it.id) }.ifBlank { "—" }
                )
                KeyValueRow("Hub configurado", if (state.hub.configured) "sim" else "não")
                KeyValueRow("Rota preferida", state.status.preferredLink?.let { humanLane(it) } ?: "—")
            }
        }

        item("links-header") {
            SectionHeader("Conexões", modifier = Modifier.padding(top = Spacing.md))
        }

        if (links.isEmpty()) {
            item("links-empty") {
                AtCard(Modifier.fillMaxWidth()) {
                    EmptyState(
                        icon = AtIcons.Lan,
                        title = "Nenhum link ativo",
                        hint = "Nenhum transporte tem rota para outro dispositivo agora."
                    )
                }
            }
        } else {
            item("links") {
                AtCard(Modifier.fillMaxWidth(), padding = 0.dp) {
                    links.forEachIndexed { index, link ->
                        if (index > 0) CardDivider()
                        Column(Modifier.fillMaxWidth().padding(Spacing.lg)) {
                            val name = state.pair.pairedDevices
                                .firstOrNull { it.deviceId == link.peerDeviceId }
                                ?.deviceName
                                ?.ifBlank { link.peerDeviceId?.take(8) }
                                ?: link.peerDeviceId?.take(8)
                                ?: link.id.take(12)
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    name,
                                    style = MaterialTheme.typography.titleSmall,
                                    color = colors.text,
                                    modifier = Modifier.weight(1f)
                                )
                                StatusPill(
                                    if (link.available) "Disponível" else "Indisponível",
                                    if (link.available) Tone.Success else Tone.Neutral
                                )
                            }
                            Text(
                                buildString {
                                    append(humanLane(link.kind))
                                    append(" · ")
                                    append(link.id)
                                    append(" · score ")
                                    append("%.1f".format(link.score))
                                    if (link.label.isNotBlank()) {
                                        append(" · ")
                                        append(link.label)
                                    }
                                },
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = FontFamily.Monospace,
                                color = colors.textMuted
                            )
                            val dirs = link.directions
                            if (dirs != null) {
                                Text(
                                    "→ ${if (dirs.outbound.ok) "ok" else "sem retorno"} · ${dirs.outbound.latencyMs ?: "—"} ms" +
                                        "    ← ${if (dirs.inbound.ok) "ok" else "sem retorno"} · ${dirs.inbound.latencyMs ?: "—"} ms",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = colors.textMuted
                                )
                            }
                        }
                    }
                }
            }
        }

        item("errors") {
            SectionHeader("Erros recentes", modifier = Modifier.padding(top = Spacing.md))
            Spacer(Modifier.height(Spacing.sm))
            AtCard(Modifier.fillMaxWidth()) {
                val errorText = state.errorMessage
                if (errorText == null) {
                    Text(
                        "Nenhum erro reportado desde que a interface abriu.",
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.textMuted
                    )
                } else {
                    Text(
                        errorText,
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        color = colors.error
                    )
                }
                Spacer(Modifier.height(Spacing.sm))
                Text(
                    "O daemon ainda não expõe o log pela API. Para ver logs, use o serviço do sistema " +
                        "que o instalador configurou.",
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.textMuted
                )
            }
        }

        item("copy") {
            Column(verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                AtButton(
                    "Copiar diagnóstico",
                    { state.copyText(buildDiagnostics(state)) },
                    icon = AtIcons.Copy
                )
                Text(
                    "O texto copiado não inclui token de pareamento, chave da rede privada nem token do hub.",
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.textMuted
                )
            }
        }
    }
}

/** Sanitized snapshot for bug reports: never includes shared secrets. */
private fun buildDiagnostics(state: SyncUiState): String {
    val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT).format(Date())
    val enabled = state.transports.transports.filter { it.enabled }.joinToString { it.id }.ifBlank { "—" }
    val available = state.transports.transports
        .filter { it.enabled && it.available }
        .joinToString { it.id }
        .ifBlank { "—" }
    return buildString {
        appendLine("Atena Sync — diagnóstico")
        appendLine("data: $stamp")
        appendLine("interface: $APP_VERSION")
        appendLine("daemon: ${state.status.version.ifBlank { "—" }} (${if (state.daemonOnline) "online" else "offline"})")
        appendLine("dispositivo: ${state.status.deviceName.ifBlank { "—" }} …${state.status.deviceId.takeLast(8)}")
        appendLine("rede: ${state.status.network}")
        appendLine("transportes habilitados: $enabled")
        appendLine("transportes disponíveis: $available")
        appendLine("hub configurado: ${state.hub.configured}")
        appendLine("links: ${state.status.links.size}")
        state.status.links.forEach { link ->
            appendLine(
                "  · ${humanLane(link.kind)} …${link.peerDeviceId?.takeLast(8) ?: "—"} " +
                    "disponível=${link.available} score=${"%.1f".format(link.score)}"
            )
        }
        appendLine("vinculados: ${state.pair.pairedDevices.size}")
        appendLine("solicitações pendentes: ${state.pendingRequestCount}")
        appendLine("clipboard: ${state.clipboardState.items} itens, ${state.clipboardState.bytes} bytes")
        appendLine("clipboard pausado: ${state.clipboardState.paused}")
        appendLine("último erro: ${state.errorMessage ?: "nenhum"}")
    }
}
