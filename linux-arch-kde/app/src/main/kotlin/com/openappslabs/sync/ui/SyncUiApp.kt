/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Atena Sync
 */

package com.openappslabs.sync.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.openappslabs.sync.ui.theme.LocalKdeColors
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private val SideRadius = RoundedCornerShape(8.dp)
private val PanelRadius = RoundedCornerShape(10.dp)

@Composable
fun SyncUiApp() {
    val scope = rememberCoroutineScope()
    val state = remember { SyncUiState(scope = scope) }
    val kde = LocalKdeColors.current
    DisposableEffect(Unit) {
        state.start()
        onDispose { state.stop() }
    }

    Row(Modifier.fillMaxSize().background(kde.background)) {
        MasterSidebar(state)
        Column(
            Modifier
                .weight(1f)
                .fillMaxHeight()
                .background(kde.background)
        ) {
            SubmenuBar(state)
            HorizontalDivider(color = kde.outline, thickness = 1.dp)
            Column(
                Modifier
                    .fillMaxSize()
                    .padding(horizontal = 32.dp, vertical = 22.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                StatusBanner(state)
                Spacer(Modifier.height(8.dp))
                when (state.master) {
                    MasterSection.Dashboard -> DashboardPane(state)
                    MasterSection.Sync -> SyncPane(state)
                    MasterSection.Clipboard -> ClipboardPane(state)
                    MasterSection.Notifications -> NotificationsPane(state)
                    MasterSection.Apps -> AppsPane(state)
                }
            }
        }
    }
}

@Composable
private fun MasterSidebar(state: SyncUiState) {
    val kde = LocalKdeColors.current
    Column(
        Modifier
            .width(212.dp)
            .fillMaxHeight()
            .background(kde.sidebar)
            .padding(horizontal = 12.dp, vertical = 18.dp)
    ) {
        Text(
            "Atena Sync",
            style = MaterialTheme.typography.titleLarge,
            color = kde.foreground,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
        )
        Text(
            "Console local",
            style = MaterialTheme.typography.bodySmall,
            color = kde.muted,
            modifier = Modifier.padding(horizontal = 10.dp).padding(bottom = 18.dp)
        )
        MasterSection.entries.forEach { section ->
            val selected = state.master == section
            val label = when (section) {
                MasterSection.Dashboard -> "Dashboard"
                MasterSection.Sync -> "Sync"
                MasterSection.Clipboard -> "Clipboard"
                MasterSection.Notifications -> "Notificações"
                MasterSection.Apps -> "Apps"
            }
            val interaction = remember { MutableInteractionSource() }
            val hovered by interaction.collectIsHoveredAsState()
            val bg = when {
                selected -> kde.selectionSoft
                hovered -> kde.foreground.copy(alpha = 0.06f)
                else -> Color.Transparent
            }
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(vertical = 2.dp)
                    .clip(SideRadius)
                    .background(bg)
                    .hoverable(interaction)
                    .clickable { state.master = section }
                    .padding(horizontal = 12.dp, vertical = 11.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    Modifier
                        .size(8.dp)
                        .clip(CircleShape)
                        .background(if (selected) kde.accent else kde.muted.copy(alpha = 0.45f))
                )
                Spacer(Modifier.width(10.dp))
                Text(
                    text = label,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                    color = if (selected) kde.accent else kde.foreground
                )
            }
        }
    }
}

@Composable
private fun SubmenuBar(state: SyncUiState) {
    val kde = LocalKdeColors.current
    val tabs: List<Pair<String, () -> Unit>> = when (state.master) {
        MasterSection.Dashboard -> listOf(
            "Visão geral" to { state.dashboardTab = DashboardTab.Overview }
        )
        MasterSection.Sync -> listOf(
            "Dispositivos" to { state.syncTab = SyncTab.Devices },
            "Pedidos" to { state.syncTab = SyncTab.Requests },
            "Manual" to { state.syncTab = SyncTab.Manual },
            "Transportes" to { state.syncTab = SyncTab.Transports }
        )
        MasterSection.Clipboard -> listOf(
            "Histórico" to { state.clipboardTab = ClipboardTab.History }
        )
        MasterSection.Notifications -> listOf(
            "Histórico" to { state.notificationsTab = NotificationsTab.History }
        )
        MasterSection.Apps -> listOf(
            "Conectados" to { state.appsTab = AppsTab.Connected },
            "Streams" to { state.appsTab = AppsTab.Streams }
        )
    }
    val selectedIndex = when (state.master) {
        MasterSection.Dashboard -> 0
        MasterSection.Sync -> state.syncTab.ordinal
        MasterSection.Clipboard -> state.clipboardTab.ordinal
        MasterSection.Notifications -> state.notificationsTab.ordinal
        MasterSection.Apps -> state.appsTab.ordinal
    }
    Row(
        Modifier
            .fillMaxWidth()
            .background(kde.background)
            .padding(horizontal = 24.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        tabs.forEachIndexed { index, (label, onClick) ->
            val selected = index == selectedIndex
            Column(
                Modifier
                    .clickable(onClick = onClick)
                    .padding(horizontal = 10.dp, vertical = 12.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text(
                    label,
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                    color = if (selected) kde.accent else kde.muted
                )
                Spacer(Modifier.height(8.dp))
                Box(
                    Modifier
                        .height(2.dp)
                        .width(if (selected) 28.dp else 0.dp)
                        .clip(RoundedCornerShape(1.dp))
                        .background(if (selected) kde.accent else Color.Transparent)
                )
            }
        }
    }
}

@Composable
private fun StatusBanner(state: SyncUiState) {
    val kde = LocalKdeColors.current
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        val ok = state.daemonOnline
        Box(
            Modifier
                .size(8.dp)
                .clip(CircleShape)
                .background(if (ok) Color(0xFF3DDC97) else kde.negative)
        )
        Text(
            if (ok) "Daemon online" else "Daemon offline",
            style = MaterialTheme.typography.bodyMedium,
            color = kde.foreground
        )
        state.errorMessage?.let {
            Text("· $it", style = MaterialTheme.typography.bodySmall, color = kde.negative)
        }
        state.actionMessage?.let {
            Text("· $it", style = MaterialTheme.typography.bodySmall, color = kde.accent)
        }
    }
}

@Composable
private fun DashboardPane(state: SyncUiState) {
    val kde = LocalKdeColors.current
    SectionTitle("Dashboard")
    Text(
        "${state.status.deviceName.ifBlank { "este PC" }} · v${state.status.version}",
        style = MaterialTheme.typography.bodyLarge,
        color = kde.muted
    )
    Spacer(Modifier.height(16.dp))
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.fillMaxWidth()) {
        StatChip("Peers", "${state.status.peers.size}", Modifier.weight(1f))
        StatChip(
            "Hub",
            if (state.status.hubConfigured) "ativo" else "off",
            Modifier.weight(1f)
        )
        StatChip(
            "Canal",
            state.status.preferredLink ?: "—",
            Modifier.weight(1f)
        )
        StatChip("Rede", humanNetwork(state.status.network), Modifier.weight(1f))
    }
    val audited = state.status.links.firstOrNull { it.id == state.status.preferredLink }
        ?: state.status.links.maxByOrNull { it.score }
    if (audited?.directions != null) {
        Spacer(Modifier.height(14.dp))
        SettingsPanel {
            Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp)) {
                Text(
                    "Auditoria ida/volta · ${laneLabel(audited.kind)} · ${audited.label.ifBlank { audited.id }}",
                    style = MaterialTheme.typography.bodySmall,
                    color = LocalKdeColors.current.muted
                )
                Spacer(Modifier.height(6.dp))
                DirectionLine(audited.directions)
            }
        }
    }
    Spacer(Modifier.height(22.dp))
    Text("Sincronizações", style = MaterialTheme.typography.titleLarge, color = kde.foreground)
    Text(
        "Atividade por stream desde o início do daemon",
        style = MaterialTheme.typography.bodySmall,
        color = kde.muted
    )
    Spacer(Modifier.height(12.dp))
    Box(
        Modifier
            .fillMaxWidth()
            .clip(PanelRadius)
            .background(kde.surface)
            .border(1.dp, kde.outline, PanelRadius)
            .padding(12.dp)
    ) {
        SyncHistoryChart(state.history.samples)
    }
    Spacer(Modifier.height(12.dp))
    Row(horizontalArrangement = Arrangement.spacedBy(18.dp)) {
        LegendDot("jotter", Color(0xFF3DAEE9))
        LegendDot("agenda", Color(0xFF27AE60))
        LegendDot("timers", Color(0xFFF39C12))
    }
}

@Composable
private fun StatChip(label: String, value: String, modifier: Modifier = Modifier) {
    val kde = LocalKdeColors.current
    Column(
        modifier
            .clip(PanelRadius)
            .background(kde.surface)
            .border(1.dp, kde.outline, PanelRadius)
            .padding(horizontal = 14.dp, vertical = 12.dp)
    ) {
        Text(label, style = MaterialTheme.typography.bodySmall, color = kde.muted)
        Spacer(Modifier.height(4.dp))
        Text(value, style = MaterialTheme.typography.titleMedium, color = kde.foreground)
    }
}

@Composable
private fun LegendDot(label: String, color: Color) {
    val kde = LocalKdeColors.current
    Row(verticalAlignment = Alignment.CenterVertically) {
        Canvas(Modifier.size(10.dp)) { drawCircle(color) }
        Spacer(Modifier.width(6.dp))
        Text(label, style = MaterialTheme.typography.bodySmall, color = kde.muted)
    }
}

@Composable
private fun SyncPane(state: SyncUiState) {
    when (state.syncTab) {
        SyncTab.Devices -> SyncDevices(state)
        SyncTab.Requests -> SyncRequests(state)
        SyncTab.Manual -> SyncManual(state)
        SyncTab.Transports -> SyncTransports(state)
    }
}

@Composable
private fun SyncDevices(state: SyncUiState) {
    SectionTitle("Dispositivos linkados")
    SettingsPanel {
        if (state.pair.pairedDevices.isEmpty()) {
            EmptyHint("Nenhum dispositivo linkado ainda.")
        } else {
            state.pair.pairedDevices.forEachIndexed { i, peer ->
                if (i > 0) PanelDivider()
                val activeLink = state.status.links
                    .filter { it.peerDeviceId == peer.deviceId }
                    .maxByOrNull { it.score }
                DeviceRow(
                    title = peer.deviceName.ifBlank { peer.deviceId },
                    subtitle = pairedSubtitle(peer.host, peer.port, state),
                    directions = activeLink?.directions,
                    lane = activeLink?.let { laneLabel(it.kind) }.orEmpty()
                )
            }
        }
    }
    Spacer(Modifier.height(20.dp))
    SectionTitle("Na mesma Wi‑Fi")
    SettingsPanel {
        val unpaired = state.pair.nearby.filter { !it.paired }
        if (unpaired.isEmpty()) {
            EmptyHint("Nenhum peer na Wi‑Fi. PC e celular precisam da mesma rede (não guest/VLAN).")
        } else {
            unpaired.forEachIndexed { i, peer ->
                if (i > 0) PanelDivider()
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            peer.deviceName.ifBlank { peer.deviceId },
                            style = MaterialTheme.typography.titleMedium,
                            color = LocalKdeColors.current.foreground
                        )
                        Text(
                            "Visível · ${peer.host}:${peer.port}",
                            style = MaterialTheme.typography.bodySmall,
                            color = LocalKdeColors.current.muted
                        )
                    }
                    Button(
                        onClick = { state.linkDevice(peer.deviceId) },
                        enabled = !state.busy,
                        shape = SideRadius,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = LocalKdeColors.current.accent,
                            contentColor = MaterialTheme.colorScheme.onPrimary
                        )
                    ) { Text("Linkar") }
                }
            }
        }
    }
    Spacer(Modifier.height(20.dp))
    PrivateApPanel(state)
}

/**
 * Private AP: the host opens a hidden Wi‑Fi whose SSID/password come from the
 * pairing token. The phone joins without typing anything (see the Android
 * "Conectar sem senha" button).
 */
@Composable
private fun PrivateApPanel(state: SyncUiState) {
    val kde = LocalKdeColors.current
    SectionTitle("Rede privada (SSID único, sem senha)")
    SettingsPanel {
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp)) {
            Text(
                "O daemon abre um Wi‑Fi oculto derivado do pareamento. " +
                    "O celular entra sozinho, sem digitar senha.",
                style = MaterialTheme.typography.bodySmall,
                color = kde.muted
            )
            Spacer(Modifier.height(10.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    if (state.ap.active) "● ativo" else "○ parado",
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (state.ap.active) Color(0xFF3DDC97) else kde.muted
                )
                Spacer(Modifier.width(12.dp))
                Text(
                    "SSID ${state.ap.ssid.ifBlank { "—" }}",
                    style = MaterialTheme.typography.bodyMedium,
                    color = kde.foreground
                )
                if (state.ap.channel > 0) {
                    Spacer(Modifier.width(10.dp))
                    Text("canal ${state.ap.channel}", style = MaterialTheme.typography.bodySmall, color = kde.muted)
                }
            }
            Spacer(Modifier.height(6.dp))
            Text(
                "PSK ${state.ap.psk.ifBlank { "—" }}",
                style = MaterialTheme.typography.bodySmall,
                color = kde.muted
            )
            if (state.ap.reason.isNotBlank()) {
                Spacer(Modifier.height(6.dp))
                Text(state.ap.reason, style = MaterialTheme.typography.bodySmall, color = kde.negative)
            }
            if (state.ap.link.isNotBlank()) {
                val clipboard = androidx.compose.ui.platform.LocalClipboardManager.current
                Spacer(Modifier.height(10.dp))
                Text(
                    "Link de conexão (contém token — trate como senha)",
                    style = MaterialTheme.typography.bodySmall,
                    color = kde.muted
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    state.ap.link,
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                    color = kde.foreground
                )
                Spacer(Modifier.height(8.dp))
                Button(
                    onClick = {
                        clipboard.setText(androidx.compose.ui.text.AnnotatedString(state.ap.link))
                        state.notify("link copiado")
                    },
                    shape = SideRadius,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = kde.surface,
                        contentColor = kde.foreground
                    )
                ) { Text("Copiar link") }
            }
            Spacer(Modifier.height(12.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Button(
                    onClick = { state.startAp() },
                    enabled = !state.busy && !state.ap.active,
                    shape = SideRadius,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = kde.accent,
                        contentColor = MaterialTheme.colorScheme.onPrimary
                    )
                ) { Text("Ligar AP") }
                Button(
                    onClick = { state.stopAp() },
                    enabled = !state.busy && state.ap.active,
                    shape = SideRadius,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = kde.surface,
                        contentColor = kde.foreground
                    )
                ) { Text("Desligar") }
            }
            Spacer(Modifier.height(8.dp))
            Text(
                "No celular: Sync → Dispositivos → “Conectar sem senha”.",
                style = MaterialTheme.typography.bodySmall,
                color = kde.muted
            )
            if (!state.ap.implemented) {
                Spacer(Modifier.height(6.dp))
                Text(
                    "Precisa hostapd + dnsmasq e root: sudo atena-sync ap up --peer <id>",
                    style = MaterialTheme.typography.bodySmall,
                    color = kde.negative
                )
            }
        }
    }
}

@Composable
private fun SyncRequests(state: SyncUiState) {
    val kde = LocalKdeColors.current
    SectionTitle("Pedidos para aceitar")
    SettingsPanel {
        if (state.pair.inbox.isEmpty()) {
            EmptyHint("Nenhum pedido agora.")
        } else {
            state.pair.inbox.forEachIndexed { i, offer ->
                if (i > 0) PanelDivider()
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            offer.fromDeviceName.ifBlank { offer.fromDeviceId },
                            style = MaterialTheme.typography.titleMedium,
                            color = kde.foreground
                        )
                        Text(
                            "Quer linkar · ${fmt(offer.at)}",
                            style = MaterialTheme.typography.bodySmall,
                            color = kde.muted
                        )
                    }
                    Button(
                        onClick = { state.acceptOffer(offer.fromDeviceId) },
                        enabled = !state.busy,
                        shape = SideRadius
                    ) { Text("Aceitar") }
                    Spacer(Modifier.width(8.dp))
                    OutlinedButton(
                        onClick = { state.rejectOffer(offer.fromDeviceId) },
                        enabled = !state.busy,
                        shape = SideRadius
                    ) { Text("Recusar") }
                }
            }
        }
    }
    Spacer(Modifier.height(20.dp))
    SectionTitle("Pedidos enviados")
    SettingsPanel {
        if (state.pair.outgoing.isEmpty()) {
            EmptyHint("Nada pendente.")
        } else {
            state.pair.outgoing.forEachIndexed { i, offer ->
                if (i > 0) PanelDivider()
                Text(
                    "Aguardando aceite · ${offer.fromDeviceName.ifBlank { "peer" }} · ${fmt(offer.at)}",
                    style = MaterialTheme.typography.bodyMedium,
                    color = kde.foreground,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp)
                )
            }
        }
    }
}

@Composable
private fun SyncManual(state: SyncUiState) {
    val kde = LocalKdeColors.current
    SectionTitle("Linkar manualmente")
    Text(
        "Cole o token do outro Atena Sync (mesmo valor nos dois aparelhos).",
        style = MaterialTheme.typography.bodyMedium,
        color = kde.muted
    )
    Spacer(Modifier.height(14.dp))
    SettingsPanel {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Token deste PC", style = MaterialTheme.typography.labelLarge, color = kde.muted)
            Text(
                state.setup.token.ifBlank { "—" },
                fontFamily = FontFamily.Monospace,
                style = MaterialTheme.typography.bodyMedium,
                color = kde.foreground
            )
            FieldColors {
                OutlinedTextField(
                    value = state.manualToken,
                    onValueChange = { state.manualToken = it },
                    label = { Text("Token do outro dispositivo") },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    shape = SideRadius,
                    colors = it
                )
            }
            Button(
                onClick = { state.applyManualToken() },
                enabled = !state.busy && state.manualToken.trim().length >= 8,
                shape = SideRadius
            ) { Text("Aplicar token") }
        }
    }
}

@Composable
private fun SyncTransports(state: SyncUiState) {
    val kde = LocalKdeColors.current
    SectionTitle("Transportes")
    Text(
        "Rede atual: ${humanNetwork(state.transports.network)}",
        style = MaterialTheme.typography.bodyMedium,
        color = kde.muted
    )
    // Scoring decision per peer: the lane, the reason it was kept, and why a
    // lane with no path was blocked. Read-only; the table is edited elsewhere.
    state.plans.plans.forEach { plan ->
        val chosen = plan.candidates.firstOrNull { it.method == plan.selected }
        val detail = when {
            plan.selected != null -> buildString {
                append("Rota: ${plan.selected}")
                plan.selectedLabel.takeIf { it.isNotBlank() }?.let { append(" · $it") }
                chosen?.interfaceName?.takeIf { it.isNotBlank() }?.let { append(" · $it") }
                chosen?.latencyMs?.let { append(" · ${it} ms") }
                chosen?.rateBytesPerSec?.takeIf { it > 0.0 }?.let {
                    append(" · ${"%.1f".format(it / 1024.0)} KiB/s")
                }
                plan.holdReason?.let { append(" · $it") }
            }
            else -> "Sem rota: " + (
                plan.candidates.firstOrNull()?.blockers?.firstOrNull() ?: "no_lane"
                )
        }
        Text(
            "${plan.deviceId.take(8)} · $detail",
            style = MaterialTheme.typography.bodySmall,
            color = kde.muted
        )
    }
    Spacer(Modifier.height(12.dp))
    SettingsPanel {
        state.transports.transports.forEachIndexed { i, t ->
            if (i > 0) PanelDivider()
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        humanTransport(t.id),
                        style = MaterialTheme.typography.titleMedium,
                        color = kde.foreground
                    )
                    Text(
                        transportDetail(t),
                        style = MaterialTheme.typography.bodySmall,
                        color = kde.muted
                    )
                }
                Switch(
                    checked = t.enabled,
                    onCheckedChange = { state.setTransport(t.id, it) },
                    enabled = t.implemented && !state.busy,
                    colors = SwitchDefaults.colors(
                        checkedTrackColor = kde.accent,
                        checkedThumbColor = Color.White,
                        uncheckedTrackColor = kde.surfaceVariant,
                        uncheckedThumbColor = kde.muted
                    )
                )
            }
        }
    }
    Spacer(Modifier.height(20.dp))
    SectionTitle("Hub (fallback internet)")
    SettingsPanel {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            FieldColors {
                OutlinedTextField(
                    value = state.hubUrlDraft,
                    onValueChange = { state.hubUrlDraft = it },
                    label = { Text("URL do hub") },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    shape = SideRadius,
                    colors = it
                )
            }
            FieldColors {
                OutlinedTextField(
                    value = state.hubTokenDraft,
                    onValueChange = { state.hubTokenDraft = it },
                    label = { Text("Token do hub") },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    shape = SideRadius,
                    colors = it
                )
            }
            Button(
                onClick = { state.applyHub() },
                enabled = !state.busy,
                shape = SideRadius
            ) { Text("Salvar hub") }
        }
    }
}

/**
 * Clipboard history shared with the phone. The pause switch is the only
 * protection against a password manager copy leaving the machine, so it sits
 * at the top and is never hidden behind a dialog.
 */
@Composable
private fun ClipboardPane(state: SyncUiState) {
    val kde = LocalKdeColors.current
    val cs = state.clipboardState
    SectionTitle("Clipboard")
    Text(
        if (!cs.enabled) {
            "Clipboard desligado neste daemon (ATENA_SYNC_CLIPBOARD=0)."
        } else {
            "${cs.items} itens · ${humanBytes(cs.bytes)} · teto ${humanBytes(cs.maxBytes)} por item · " +
                "histórico ${cs.history}"
        },
        style = MaterialTheme.typography.bodyMedium,
        color = kde.muted
    )
    Spacer(Modifier.height(12.dp))
    SettingsPanel {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    if (cs.paused) "Pausado" else "Sincronizando",
                    style = MaterialTheme.typography.titleMedium,
                    color = if (cs.paused) kde.negative else kde.foreground
                )
                Text(
                    if (cs.paused) {
                        "Nada entra nem sai. Use antes de copiar uma senha."
                    } else {
                        "Texto, imagem e arquivo copiados aqui chegam no celular."
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = kde.muted
                )
            }
            Switch(
                checked = cs.paused,
                onCheckedChange = { state.setClipboardPaused(it) },
                enabled = cs.enabled && !state.busy,
                colors = SwitchDefaults.colors(
                    checkedTrackColor = kde.negative,
                    checkedThumbColor = Color.White,
                    uncheckedTrackColor = kde.surfaceVariant,
                    uncheckedThumbColor = kde.muted
                )
            )
        }
        PanelDivider()
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Button(onClick = { state.clearClipboard() }, enabled = !state.busy, shape = SideRadius) {
                Text("Limpar histórico")
            }
        }
    }
    Spacer(Modifier.height(20.dp))
    SectionTitle("Histórico")
    SettingsPanel {
        val items = state.clipboardItems.items.asReversed()
        if (items.isEmpty()) {
            EmptyHint("Nada copiado ainda. Copie um texto no PC ou compartilhe algo do celular.")
        } else {
            items.forEachIndexed { i, item ->
                if (i > 0) PanelDivider()
                ClipboardRow(item) { state.reapplyClipboard(item.itemId) }
            }
        }
    }
}

@Composable
private fun ClipboardRow(item: ClipboardItemDto, onReapply: () -> Unit) {
    val kde = LocalKdeColors.current
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            val title = when (item.kind) {
                "image" -> "Imagem · ${item.fileName.ifBlank { "clipboard" }}"
                "files" -> "Arquivo · ${item.fileName.ifBlank { "arquivo" }}"
                else -> item.text.lineSequence().firstOrNull().orEmpty().take(90)
                    .ifBlank { "(vazio)" }
            }
            Text(
                if (item.skipped) "$title · grande demais" else title,
                style = MaterialTheme.typography.titleMedium,
                color = kde.foreground
            )
            Text(
                buildString {
                    append(kindLabel(item.kind))
                    append(" · ")
                    append(item.originName.ifBlank { item.originDeviceId.take(8) })
                    append(" · ")
                    append(fmt(item.createdAt))
                    if (item.sizeBytes > 0) {
                        append(" · ")
                        append(humanBytes(item.sizeBytes))
                    }
                    if (item.applied) append(" · aplicado")
                },
                style = MaterialTheme.typography.bodySmall,
                color = kde.muted
            )
        }
        TextButton(onClick = onReapply, enabled = !item.skipped) { Text("Reaplicar") }
    }
}

/**
 * System notifications mirrored with the phone. Display-only: the full title
 * and body travel, without remote dismiss or reply.
 */
@Composable
private fun NotificationsPane(state: SyncUiState) {
    val kde = LocalKdeColors.current
    val ns = state.notificationState
    SectionTitle("Notificações")
    Text(
        when {
            !ns.enabled -> "Espelhamento desligado neste daemon (ATENA_SYNC_NOTIFICATIONS=0)."
            !ns.capture && ns.apply -> "${ns.items} itens · histórico ${ns.history}. " +
                "Só entrada: o celular aparece aqui; o PC não vai para o celular."
            ns.capture && !ns.apply -> "${ns.items} itens · histórico ${ns.history}. " +
                "Só saída: o PC envia, mas não exibe o que chega."
            else -> "${ns.items} itens · histórico ${ns.history}. " +
                "Nos dois sentidos."
        },
        style = MaterialTheme.typography.bodyMedium,
        color = kde.muted
    )
    Spacer(Modifier.height(12.dp))
    SettingsPanel {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    if (ns.paused) "Pausado" else "Sincronizando",
                    style = MaterialTheme.typography.titleMedium,
                    color = if (ns.paused) kde.negative else kde.foreground
                )
                Text(
                    when {
                        ns.paused -> "Nada entra nem sai."
                        !ns.capture -> "O que chega do celular aparece aqui."
                        else -> "WhatsApp, e-mail e o resto aparecem no outro aparelho."
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = kde.muted
                )
            }
            Switch(
                checked = ns.paused,
                onCheckedChange = { state.setNotificationPaused(it) },
                enabled = ns.enabled && !state.busy,
                colors = SwitchDefaults.colors(
                    checkedTrackColor = kde.negative,
                    checkedThumbColor = Color.White,
                    uncheckedTrackColor = kde.surfaceVariant,
                    uncheckedThumbColor = kde.muted
                )
            )
        }
        PanelDivider()
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Button(onClick = { state.clearNotifications() }, enabled = !state.busy, shape = SideRadius) {
                Text("Limpar histórico")
            }
        }
    }
    Spacer(Modifier.height(20.dp))
    SectionTitle("Histórico")
    SettingsPanel {
        val items = state.notificationItems.items.asReversed()
        if (items.isEmpty()) {
            EmptyHint("Nenhuma notificação ainda. Espere um popup no PC ou no celular.")
        } else {
            items.forEachIndexed { i, item ->
                if (i > 0) PanelDivider()
                NotificationRow(item) { state.reapplyNotification(item.itemId) }
            }
        }
    }
}

@Composable
private fun NotificationRow(item: NotificationItemDto, onReapply: () -> Unit) {
    val kde = LocalKdeColors.current
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            val headline = item.title.ifBlank { item.appName.ifBlank { item.appId } }
                .ifBlank { "(sem título)" }
            Text(headline, style = MaterialTheme.typography.titleMedium, color = kde.foreground)
            if (item.body.isNotBlank()) {
                Text(
                    item.body.take(180),
                    style = MaterialTheme.typography.bodySmall,
                    color = kde.foreground.copy(alpha = 0.85f)
                )
            }
            Text(
                buildString {
                    append(item.appName.ifBlank { item.appId }.ifBlank { "app" })
                    append(" · ")
                    append(item.originName.ifBlank { item.originDeviceId.take(8) })
                    append(" · ")
                    append(fmt(item.createdAt))
                    if (item.applied) append(" · exibida")
                },
                style = MaterialTheme.typography.bodySmall,
                color = kde.muted
            )
        }
        TextButton(onClick = onReapply) { Text("Reexibir") }
    }
}

private fun kindLabel(kind: String): String = when (kind) {
    "image" -> "imagem"
    "files" -> "arquivo"
    else -> "texto"
}

@Composable
private fun AppsPane(state: SyncUiState) {
    val kde = LocalKdeColors.current
    when (state.appsTab) {
        AppsTab.Connected -> {
            SectionTitle("Apps conectados")
            SettingsPanel {
                if (state.status.apps.isEmpty() && state.instances.instances.isEmpty()) {
                    EmptyHint("Nenhum app sincronizou ainda. Abra Jotter ou Agenda.")
                } else {
                    state.status.apps.forEachIndexed { i, app ->
                        if (i > 0) PanelDivider()
                        DeviceRow(
                            title = "${app.deviceName.ifBlank { app.deviceId }} · ${app.stream}",
                            subtitle = "${app.lastPushed}↑ ${app.lastPulled}↓ · ${fmt(app.lastSyncAt)}"
                        )
                    }
                }
            }
            if (state.instances.instances.isNotEmpty()) {
                Spacer(Modifier.height(20.dp))
                SectionTitle("Instâncias registradas")
                SettingsPanel {
                    state.instances.instances.forEachIndexed { i, inst ->
                        if (i > 0) PanelDivider()
                        DeviceRow(
                            title = inst.name.ifBlank { inst.instanceId },
                            subtitle = "markers: ${inst.markers.joinToString().ifBlank { "—" }} · ${inst.deviceId.take(8)}"
                        )
                    }
                }
            }
        }
        AppsTab.Streams -> {
            SectionTitle("Streams")
            SettingsPanel {
                state.status.streams.forEachIndexed { i, stream ->
                    if (i > 0) PanelDivider()
                    val via = when {
                        stream.lastVia.isBlank() -> "—"
                        stream.lastTarget.isBlank() -> stream.lastVia
                        else -> "${stream.lastVia} → ${stream.lastTarget}"
                    }
                    DeviceRow(
                        title = stream.id,
                        subtitle = buildString {
                            append(if (stream.lastSyncAt > 0) fmt(stream.lastSyncAt) else "ainda não")
                            append(" · ")
                            append(if (stream.lastOk) "ok" else "erro")
                            append(" · ")
                            append(via)
                        }
                    )
                }
            }
            Spacer(Modifier.height(12.dp))
            Text(
                "Réplicas · notes ${state.status.replicas.notes} · events ${state.status.replicas.events} · timers ${state.status.replicas.timers}",
                style = MaterialTheme.typography.bodySmall,
                color = kde.muted
            )
        }
    }
}

@Composable
private fun SettingsPanel(content: @Composable () -> Unit) {
    val kde = LocalKdeColors.current
    Column(
        Modifier
            .fillMaxWidth()
            .clip(PanelRadius)
            .background(kde.surface)
            .border(1.dp, kde.outline, PanelRadius)
    ) { content() }
}

@Composable
private fun PanelDivider() {
    HorizontalDivider(
        color = LocalKdeColors.current.outline,
        thickness = 1.dp,
        modifier = Modifier.padding(horizontal = 16.dp)
    )
}

@Composable
private fun EmptyHint(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.bodyMedium,
        color = LocalKdeColors.current.muted,
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 18.dp)
    )
}

@Composable
private fun SectionTitle(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.headlineSmall,
        color = LocalKdeColors.current.foreground,
        modifier = Modifier.padding(bottom = 10.dp)
    )
}

@Composable
private fun DeviceRow(
    title: String,
    subtitle: String,
    directions: DirectionsDto? = null,
    lane: String = ""
) {
    val kde = LocalKdeColors.current
    Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
        Text(title, style = MaterialTheme.typography.titleMedium, color = kde.foreground)
        Spacer(Modifier.height(2.dp))
        Text(subtitle, style = MaterialTheme.typography.bodySmall, color = kde.muted)
        if (directions != null) {
            Spacer(Modifier.height(6.dp))
            DirectionLine(directions, lane)
        }
    }
}

/** `→ ok · 12 ms · 3 itens · 120 KB/s` / `← bloqueado` — the bidirectional audit. */
@Composable
private fun DirectionLine(directions: DirectionsDto, lane: String = "") {
    val kde = LocalKdeColors.current
    Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        if (lane.isNotBlank()) {
            Text(lane, style = MaterialTheme.typography.bodySmall, color = kde.muted)
        }
        DirectionChip("→", directions.outbound, okColor = Color(0xFF3DDC97), failColor = kde.negative, muted = kde.muted)
        DirectionChip("←", directions.inbound, okColor = Color(0xFF3DDC97), failColor = kde.negative, muted = kde.muted)
    }
}

@Composable
private fun DirectionChip(
    arrow: String,
    dir: DirectionDto,
    okColor: Color,
    failColor: Color,
    muted: Color
) {
    val text = buildString {
        append(arrow)
        append(' ')
        append(if (dir.ok) "ok" else "sem retorno")
        dir.latencyMs?.let { append(" · ${it} ms") }
        if (dir.items > 0) append(" · ${dir.items} itens")
        if (dir.bytesPerSec > 1) append(" · ${humanRate(dir.bytesPerSec)}")
        if (!dir.ok && dir.failures > 0) append(" (${dir.failures} falhas)")
    }
    Text(
        text,
        style = MaterialTheme.typography.bodySmall,
        color = when {
            dir.ok -> okColor
            dir.failures > 0 || dir.lastAt > 0 -> failColor
            else -> muted
        }
    )
}

private fun humanBytes(bytes: Long): String = when {
    bytes >= 1_048_576 -> String.format("%.1f MB", bytes / 1_048_576.0)
    bytes >= 1024 -> String.format("%.1f KB", bytes / 1024.0)
    else -> "$bytes B"
}

private fun humanRate(bytesPerSec: Double): String = when {
    bytesPerSec >= 1_048_576 -> String.format("%.1f MB/s", bytesPerSec / 1_048_576.0)
    bytesPerSec >= 1024 -> String.format("%.0f KB/s", bytesPerSec / 1024.0)
    else -> String.format("%.0f B/s", bytesPerSec)
}

private fun laneLabel(kind: String): String = when (kind) {
    "ap" -> "AP privado"
    "lan" -> "LAN"
    else -> kind
}

@Composable
private fun FieldColors(content: @Composable (androidx.compose.material3.TextFieldColors) -> Unit) {
    val kde = LocalKdeColors.current
    content(
        OutlinedTextFieldDefaults.colors(
            focusedTextColor = kde.foreground,
            unfocusedTextColor = kde.foreground,
            focusedBorderColor = kde.accent,
            unfocusedBorderColor = kde.outline,
            focusedLabelColor = kde.accent,
            unfocusedLabelColor = kde.muted,
            cursorColor = kde.accent,
            focusedContainerColor = Color.Transparent,
            unfocusedContainerColor = Color.Transparent
        )
    )
}

private fun pairedSubtitle(host: String, port: Int, state: SyncUiState): String {
    if (host.isNotBlank()) return "Linkado · $host:$port"
    val viaHub = state.status.preferredLink?.startsWith("hub") == true ||
        state.status.hubConfigured
    return if (viaHub) {
        "Linkado · sync via hub (LAN bloqueada nesta Wi‑Fi)"
    } else {
        "Linkado · offline na LAN (mesma Wi‑Fi necessária)"
    }
}

private fun humanTransport(id: String): String = when (id) {
    "lan" -> "LAN / AP local (PC)"
    "hub_wifi" -> "Hub via Wi‑Fi"
    "hub_cellular" -> "Hub via celular"
    "wifi_direct" -> "Wi‑Fi Direct"
    "bluetooth" -> "Bluetooth"
    else -> id
}

private fun transportDetail(t: TransportDto): String = when {    !t.implemented -> "Ainda não disponível"
    !t.available -> humanReason(t.reason)
    else -> "Disponível"
}

private fun humanReason(reason: String): String = when (reason) {
    "no_peers" -> "Nenhum peer na rede"
    "hub_not_configured" -> "Hub não configurado"
    "wrong_network" -> "Rede incompatível"
    else -> reason.ifBlank { "Indisponível" }
}

private fun humanNetwork(raw: String): String = when (raw) {
    "wifi_or_ethernet", "wifi", "ethernet" -> "Wi‑Fi / Ethernet"
    "cellular" -> "Celular"
    "unknown" -> "Desconhecida"
    else -> raw
}

private fun fmt(epochMs: Long): String {
    if (epochMs <= 0L) return "—"
    return SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date(epochMs))
}
