/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Atena Sync
 */

package com.openappslabs.sync.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.openappslabs.sync.ui.Destination
import com.openappslabs.sync.ui.SettingsRoute
import com.openappslabs.sync.ui.SyncUiState
import com.openappslabs.sync.ui.components.AtCard
import com.openappslabs.sync.ui.components.AtIcons
import com.openappslabs.sync.ui.components.CardDivider
import com.openappslabs.sync.ui.components.IconBadge
import com.openappslabs.sync.ui.components.KeyValueRow
import com.openappslabs.sync.ui.components.ScreenScaffold
import com.openappslabs.sync.ui.components.SectionHeader
import com.openappslabs.sync.ui.components.SettingRow
import com.openappslabs.sync.ui.components.StatusPill
import com.openappslabs.sync.ui.components.Tone
import com.openappslabs.sync.ui.theme.Atena
import com.openappslabs.sync.ui.theme.Spacing
import com.openappslabs.sync.ui.theme.ThemeMode

@Composable
fun SettingsScreen(state: SyncUiState) {
    when (state.settingsRoute) {
        SettingsRoute.Root -> SettingsRoot(state)
        SettingsRoute.Transports -> TransportsScreen(state)
        SettingsRoute.PrivateNetwork -> PrivateNetworkScreen(state)
        SettingsRoute.LocalService -> LocalServiceScreen(state)
        SettingsRoute.Diagnostics -> DiagnosticsScreen(state)
        SettingsRoute.Appearance -> AppearanceScreen(state)
        SettingsRoute.About -> AboutScreen(state)
    }
}

@Composable
private fun SettingsRoot(state: SyncUiState) {
    val colors = Atena.colors
    ScreenScaffold(
        title = "Ajustes",
        subtitle = "Conectividade, aplicativo e sistema"
    ) {
        item("connectivity") {
            SectionHeader("Conectividade", modifier = Modifier.padding(top = Spacing.xs))
            Spacer(Modifier.height(Spacing.sm))
            AtCard(Modifier.fillMaxWidth(), padding = 0.dp) {
                SettingRow(
                    icon = AtIcons.Lan,
                    title = "Transportes",
                    description = "Rede local, rede privada, hub e internet",
                    onClick = { state.settingsRoute = SettingsRoute.Transports }
                )
                CardDivider()
                SettingRow(
                    icon = AtIcons.Wifi,
                    title = "Rede privada — conexão automática",
                    description = "Conexão direta entre dispositivos sem digitar senha",
                    onClick = { state.settingsRoute = SettingsRoute.PrivateNetwork }
                )
            }
        }

        item("app") {
            SectionHeader("Aplicativo", modifier = Modifier.padding(top = Spacing.md))
            Spacer(Modifier.height(Spacing.sm))
            AtCard(Modifier.fillMaxWidth(), padding = 0.dp) {
                SettingRow(
                    icon = AtIcons.Clipboard,
                    title = "Clipboard",
                    description = "Sincronização, pausa, limites e histórico",
                    onClick = { state.open(Destination.Clipboard) }
                )
                CardDivider()
                SettingRow(
                    icon = AtIcons.Bell,
                    title = "Notificações",
                    description = "Espelhamento entre dispositivos",
                    onClick = { state.open(Destination.Notifications) }
                )
                CardDivider()
                SettingRow(
                    icon = AtIcons.Apps,
                    title = "Apps e streams",
                    description = "Apps sincronizando, instâncias e réplicas",
                    onClick = { state.open(Destination.Apps) }
                )
                CardDivider()
                SettingRow(
                    icon = AtIcons.Eye,
                    title = "Aparência",
                    description = "Tema claro, escuro ou seguir o sistema",
                    onClick = { state.settingsRoute = SettingsRoute.Appearance }
                )
            }
        }

        item("system") {
            SectionHeader("Sistema", modifier = Modifier.padding(top = Spacing.md))
            Spacer(Modifier.height(Spacing.sm))
            AtCard(Modifier.fillMaxWidth(), padding = 0.dp) {
                SettingRow(
                    icon = AtIcons.Server,
                    title = "Serviço local",
                    description = "Estado, versões, portas e comunicação com a interface",
                    onClick = { state.settingsRoute = SettingsRoute.LocalService }
                )
                CardDivider()
                SettingRow(
                    icon = AtIcons.Gauge,
                    title = "Diagnóstico",
                    description = "Transportes, rotas, erros e copiar informações técnicas",
                    onClick = { state.settingsRoute = SettingsRoute.Diagnostics }
                )
                CardDivider()
                SettingRow(
                    icon = AtIcons.Info,
                    title = "Sobre o Atena Sync",
                    description = "Versão, protocolo e projeto",
                    onClick = { state.settingsRoute = SettingsRoute.About }
                )
            }
        }

        item("footer") {
            Text(
                "Alterar limites do clipboard e o log detalhado ainda não são expostos pelo daemon. " +
                    "O reinício do serviço fica em Serviço local.",
                style = MaterialTheme.typography.bodySmall,
                color = colors.textMuted,
                modifier = Modifier.padding(top = Spacing.sm)
            )
        }
    }
}

@Composable
private fun AppearanceScreen(state: SyncUiState) {
    val colors = Atena.colors
    ScreenScaffold(
        title = "Aparência",
        subtitle = "Tema da interface",
        onBack = { state.settingsRoute = SettingsRoute.Root }
    ) {
        item("theme") {
            AtCard(Modifier.fillMaxWidth(), padding = 0.dp) {
                ThemeOption(
                    title = "Seguir o sistema",
                    description = "Usa o tema claro ou escuro do sistema operacional",
                    selected = state.themeMode == ThemeMode.System
                ) { state.applyThemeMode(ThemeMode.System) }
                CardDivider()
                ThemeOption(
                    title = "Escuro",
                    description = "Fundo #181A1F com destaque amarelo",
                    selected = state.themeMode == ThemeMode.Dark
                ) { state.applyThemeMode(ThemeMode.Dark) }
                CardDivider()
                ThemeOption(
                    title = "Claro",
                    description = "Fundo claro com o mesmo destaque",
                    selected = state.themeMode == ThemeMode.Light
                ) { state.applyThemeMode(ThemeMode.Light) }
            }
        }
        item("note") {
            Column {
                Text(
                    "A preferência fica salva neste computador e não muda nada no daemon.",
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.textMuted
                )
                Spacer(Modifier.height(Spacing.sm))
                SectionHeader("Cores do tema", subtitle = "Tokens usados por todas as telas")
                Spacer(Modifier.height(Spacing.sm))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                    Swatch("Fundo", colors.background, Modifier.weight(1f))
                    Swatch("Superfície", colors.surface, Modifier.weight(1f))
                    Swatch("Primária", colors.primary, Modifier.weight(1f))
                    Swatch("Texto", colors.text, Modifier.weight(1f))
                    Swatch("Sucesso", colors.success, Modifier.weight(1f))
                    Swatch("Erro", colors.error, Modifier.weight(1f))
                }
            }
        }
    }
}

@Composable
private fun Swatch(label: String, color: Color, modifier: Modifier = Modifier) {
    val shape = RoundedCornerShape(8.dp)
    Column(modifier) {
        Box(
            Modifier
                .fillMaxWidth()
                .height(34.dp)
                .padding(top = 2.dp)
                .clip(shape)
                .background(color)
                .border(1.dp, Atena.colors.border, shape)
        )
        Spacer(Modifier.height(4.dp))
        Text(
            label,
            style = MaterialTheme.typography.labelSmall,
            color = Atena.colors.textMuted,
            maxLines = 1
        )
    }
}

@Composable
private fun ThemeOption(
    title: String,
    description: String,
    selected: Boolean,
    onClick: () -> Unit
) {
    val colors = Atena.colors
    SettingRow(
        icon = AtIcons.Eye,
        title = title,
        description = description,
        onClick = onClick,
        trailing = {
            if (selected) {
                StatusPill("Atual", Tone.Accent)
            } else {
                Icon(AtIcons.ChevronRight, null, tint = colors.textMuted, modifier = Modifier.size(18.dp))
            }
        }
    )
}

@Composable
private fun AboutScreen(state: SyncUiState) {
    val colors = Atena.colors
    ScreenScaffold(
        title = "Sobre o Atena Sync",
        subtitle = "Ferramenta de integração entre dispositivos",
        onBack = { state.settingsRoute = SettingsRoute.Root }
    ) {
        item("brand") {
            AtCard(Modifier.fillMaxWidth(), padding = 18.dp) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconBadge(AtIcons.Sync, tone = Tone.Accent, size = 46.dp)
                    Column(Modifier.padding(start = 12.dp)) {
                        Text("Atena Sync", style = MaterialTheme.typography.titleLarge, color = colors.text)
                        Text(
                            "Sincronização local entre seus dispositivos",
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.textMuted
                        )
                    }
                }
                Spacer(Modifier.height(12.dp))
                CardDivider()
                Spacer(Modifier.height(12.dp))
                Text(
                    "O daemon mantém réplicas e escolhe o melhor transporte entre os aparelhos. Os apps continuam " +
                        "local-first; o Atena Sync só transporta o que eles publicam.",
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.textMuted
                )
            }
        }
        item("details") {
            AtCard(Modifier.fillMaxWidth()) {
                KeyValueRow("Aplicativo", "Atena Sync · console desktop")
                KeyValueRow("Versão da interface", APP_VERSION)
                KeyValueRow(
                    "Versão do daemon",
                    state.status.version.ifBlank { "—" }
                )
                KeyValueRow(
                    "Protocolo",
                    "Atena Protocol v1 (streams universais)"
                )
                KeyValueRow(
                    "Identificador deste dispositivo",
                    state.status.deviceId.ifBlank { "—" },
                    mono = true
                )
                KeyValueRow(
                    "Licença",
                    "GNU GPL v3"
                )
            }
        }
        item("project") {
            Column {
                Text(
                    "Projeto e créditos",
                    style = MaterialTheme.typography.titleMedium,
                    color = colors.text
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    "Desenvolvido pela Open Apps Labs. Código-fonte, protocolo e documentação: " +
                        "github.com/Pilha-DS/Atena-Connections. A licença completa está no arquivo LICENSE do projeto.",
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.textMuted
                )
            }
        }
    }
}

/** Kept in sync with `version` in the Gradle build. */
const val APP_VERSION = "0.1.0"
