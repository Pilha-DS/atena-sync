/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Atena Sync
 */

package com.openappslabs.sync.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import com.openappslabs.sync.ui.SettingsRoute
import com.openappslabs.sync.ui.SyncUiState
import com.openappslabs.sync.ui.components.AtButton
import com.openappslabs.sync.ui.components.AtCard
import com.openappslabs.sync.ui.components.AtIcons
import com.openappslabs.sync.ui.components.ButtonVariant
import com.openappslabs.sync.ui.components.CardDivider
import com.openappslabs.sync.ui.components.FilterChip
import com.openappslabs.sync.ui.components.IconBadge
import com.openappslabs.sync.ui.components.KeyValueRow
import com.openappslabs.sync.ui.components.ScreenScaffold
import com.openappslabs.sync.ui.components.SectionHeader
import com.openappslabs.sync.ui.components.SettingRow
import com.openappslabs.sync.ui.components.StatusPill
import com.openappslabs.sync.ui.components.ToggleRow
import com.openappslabs.sync.ui.components.Tone
import com.openappslabs.sync.ui.theme.Atena
import com.openappslabs.sync.ui.theme.Spacing

private const val AP_UP_COMMAND = "sudo atena-sync ap up --peer <id-do-celular>"
private const val AP_DOWN_COMMAND = "sudo atena-sync ap down"

@Composable
fun PrivateNetworkScreen(state: SyncUiState) {
    val colors = Atena.colors
    val ap = state.ap
    var revealSecrets by remember { mutableStateOf(false) }

    ScreenScaffold(
        title = "Rede privada",
        subtitle = "Conexão automática — o usuário não digita senha",
        onBack = { state.settingsRoute = SettingsRoute.Root }
    ) {
        item("auto") {
            AtCard(Modifier.fillMaxWidth(), padding = 0.dp) {
                ToggleRow(
                    title = "Conexão automática do AP",
                    description = "O daemon sobe ou entra na rede privada conforme o papel escolhido.",
                    checked = state.apSettings.autoConnect,
                    onCheckedChange = { state.setApAutoConnect(it) },
                    enabled = !state.busy,
                    icon = AtIcons.Wifi
                )
                CardDivider()
                Column(
                    Modifier.padding(Spacing.lg),
                    verticalArrangement = Arrangement.spacedBy(Spacing.sm)
                ) {
                    Text(
                        "Papel neste dispositivo",
                        style = MaterialTheme.typography.titleMedium,
                        color = colors.text
                    )
                    Text(
                        apRoleDescription(state.apSettings.role),
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.textMuted
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                        FilterChip(
                            "Automático",
                            selected = state.apSettings.role == "auto",
                            onClick = { state.setApRoleMode("auto") }
                        )
                        FilterChip(
                            "Só hospedar",
                            selected = state.apSettings.role == "host",
                            onClick = { state.setApRoleMode("host") }
                        )
                        FilterChip(
                            "Só conectar",
                            selected = state.apSettings.role == "join",
                            onClick = { state.setApRoleMode("join") }
                        )
                    }
                    Text(
                        "Exemplo: no celular, “Só conectar” entra no AP do PC sem criar AP próprio. " +
                            "Quando o celular entra no AP do PC, o PC faz NAT e o celular usa a internet " +
                            "dele como ponte. “Só hospedar” faz o inverso.",
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.textMuted
                    )
                }
            }
        }

        item("state") {
            AtCard(
                Modifier.fillMaxWidth(),
                padding = 18.dp,
                borderColor = if (ap.active) colors.success.copy(alpha = 0.35f) else colors.border
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconBadge(
                        AtIcons.Wifi,
                        tone = if (ap.active) Tone.Success else Tone.Neutral,
                        size = 44.dp
                    )
                    Spacer(Modifier.size(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(
                            if (ap.active) "Rede privada ativa" else "Rede privada parada",
                            style = MaterialTheme.typography.titleLarge,
                            color = colors.text
                        )
                        Text(
                            if (ap.implemented) {
                                when {
                                    !ap.active -> "Pronta para conectar ou hospedar"
                                    ap.role == "client" -> "Conectado ao AP do outro dispositivo"
                                    ap.role == "host" -> "Hospedada por este dispositivo"
                                    else -> "Ativa"
                                }
                            } else {
                                "Hospedagem indisponível neste daemon"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.textMuted
                        )
                    }
                    StatusPill(
                        if (ap.active) "Ativa" else "Parada",
                        if (ap.active) Tone.Success else Tone.Neutral
                    )
                }
                Spacer(Modifier.height(14.dp))
                CardDivider()
                Spacer(Modifier.height(12.dp))
                KeyValueRow(
                    "Responsável",
                    when {
                        ap.active && ap.role == "client" -> "Outro dispositivo (você entrou no AP dele)"
                        ap.active && ap.role == "host" -> "Este dispositivo"
                        else -> "Nenhum"
                    }
                )
                KeyValueRow(
                    "Papel efetivo",
                    when (state.apSettings.effectiveRole) {
                        "host" -> "Hospedar"
                        "join" -> "Conectar"
                        else -> "Desligado"
                    }
                )
                KeyValueRow("Rede (SSID)", ap.ssid.ifBlank { "—" }, mono = true)
                KeyValueRow(
                    "Chave (PSK)",
                    if (ap.psk.isBlank()) "—" else if (revealSecrets) ap.psk else "•".repeat(12),
                    mono = true
                )
                KeyValueRow("Canal", if (ap.channel > 0) "${ap.channel}" else "—")
                KeyValueRow("Endereço", if (ap.host.isBlank()) "—" else "${ap.host}:${ap.port}", mono = true)
                KeyValueRow("Dispositivos vinculados", "${state.pair.pairedDevices.size}")
                if (ap.reason.isNotBlank()) {
                    KeyValueRow("Motivo", ap.reason, valueColor = colors.warning)
                }
                Spacer(Modifier.height(Spacing.sm))
                Text(
                    "Sem digitar senha não significa sem autenticação: a rede usa uma chave derivada do " +
                        "pareamento. Quem não tem o token não entra.",
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.textMuted
                )
            }
        }

        item("actions") {
            Column(verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                Row(horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                    AtButton(
                        if (ap.active) "Rede já ativa" else "Hospedar rede privada",
                        { state.startAp() },
                        enabled = ap.implemented && !ap.active && !state.busy,
                        icon = AtIcons.Wifi
                    )
                    AtButton(
                        "Desconectar",
                        { state.stopAp() },
                        variant = ButtonVariant.Secondary,
                        enabled = ap.active && !state.busy
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                    AtButton(
                        if (revealSecrets) "Ocultar chave" else "Revelar chave",
                        { revealSecrets = !revealSecrets },
                        variant = ButtonVariant.Secondary,
                        icon = if (revealSecrets) AtIcons.EyeOff else AtIcons.Eye
                    )
                    AtButton(
                        "Copiar chave",
                        { state.copyText(ap.psk) },
                        variant = ButtonVariant.Secondary,
                        icon = AtIcons.Copy,
                        enabled = ap.psk.isNotBlank()
                    )
                }
                Text(
                    "No celular, a ação equivalente é Conectar automaticamente. Esquecer rede existe apenas " +
                        "no app Android, porque é ele que guarda a sugestão de Wi-Fi.",
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.textMuted
                )
            }
        }

        if (ap.link.isNotBlank()) {
            item("link") {
                AtCard(Modifier.fillMaxWidth()) {
                    Text(
                        "Link de conexão",
                        style = MaterialTheme.typography.titleMedium,
                        color = colors.text
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "Contém o token de pareamento. Trate como senha e não compartilhe em conversas públicas.",
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.textMuted
                    )
                    Spacer(Modifier.height(8.dp))
                    Text(
                        if (revealSecrets) ap.link else "•".repeat(24),
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        color = colors.text
                    )
                    Spacer(Modifier.height(10.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                        AtButton(
                            if (revealSecrets) "Ocultar link" else "Revelar link",
                            { revealSecrets = !revealSecrets },
                            variant = ButtonVariant.Secondary,
                            icon = if (revealSecrets) AtIcons.EyeOff else AtIcons.Eye
                        )
                        AtButton(
                            "Copiar link",
                            { state.copyText(ap.link) },
                            variant = ButtonVariant.Secondary,
                            icon = AtIcons.Copy
                        )
                    }
                }
            }
        }

        item("advanced-header") {
            SectionHeader(
                "Configuração avançada",
                "Requisitos e comandos do hospedeiro",
                Modifier.padding(top = Spacing.md)
            )
        }

        item("advanced") {
            AtCard(Modifier.fillMaxWidth(), padding = 0.dp) {
                SettingRow(
                    icon = AtIcons.Lock,
                    title = if (state.advancedNetworkOpen) "Ocultar instruções" else "Mostrar instruções",
                    description = "hostapd, dnsmasq e permissões de root",
                    onClick = { state.advancedNetworkOpen = !state.advancedNetworkOpen }
                )
                if (state.advancedNetworkOpen) {
                    CardDivider()
                    Column(Modifier.padding(Spacing.lg), verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                        Text(
                            "Hospedar a rede exige hostapd + dnsmasq e root no hospedeiro. A disponibilidade " +
                                "depende do hardware e do sistema operacional.",
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.textMuted
                        )
                        CommandLine(
                            AP_UP_COMMAND,
                            onCopy = { state.copyText(AP_UP_COMMAND) }
                        )
                        CommandLine(
                            AP_DOWN_COMMAND,
                            onCopy = { state.copyText(AP_DOWN_COMMAND) }
                        )
                        Text(
                            "--peer recebe o identificador do outro dispositivo. Use o identificador mostrado " +
                                "nos detalhes do dispositivo.",
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.textMuted
                        )
                    }
                }
            }
        }
    }
}

private fun apRoleDescription(role: String): String = when (role) {
    "host" -> "Este dispositivo hospeda o AP e não entra no AP do outro."
    "join" -> "Entra no AP do outro e não cria AP próprio."
    else -> "Segue os toggles de hospedar/conectar; PC tende a hospedar e celular a entrar."
}

@Composable
private fun CommandLine(command: String, onCopy: () -> Unit) {
    val colors = Atena.colors
    Row(
        Modifier
            .fillMaxWidth()
            .clip(androidx.compose.foundation.shape.RoundedCornerShape(10.dp))
            .background(colors.background)
            .border(
                1.dp,
                colors.border,
                androidx.compose.foundation.shape.RoundedCornerShape(10.dp)
            )
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            command,
            style = MaterialTheme.typography.bodySmall,
            fontFamily = FontFamily.Monospace,
            color = colors.text,
            modifier = Modifier.weight(1f)
        )
        Spacer(Modifier.size(Spacing.sm))
        AtButton("Copiar", onCopy, variant = ButtonVariant.Secondary, icon = AtIcons.Copy)
    }
}
