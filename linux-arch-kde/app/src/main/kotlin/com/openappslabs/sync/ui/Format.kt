/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Atena Sync
 */

package com.openappslabs.sync.ui

import com.openappslabs.sync.ui.components.AtIcons
import androidx.compose.ui.graphics.vector.ImageVector
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Human text shared by every screen. Raw daemon codes never reach the main UI. */
fun fmtTime(epochMs: Long): String {
    if (epochMs <= 0L) return "—"
    return SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date(epochMs))
}

fun fmtDateTime(epochMs: Long): String {
    if (epochMs <= 0L) return "—"
    return SimpleDateFormat("dd/MM · HH:mm", Locale.getDefault()).format(Date(epochMs))
}

fun fmtRelative(epochMs: Long): String {
    if (epochMs <= 0L) return "—"
    val delta = System.currentTimeMillis() - epochMs
    return when {
        delta < 45_000L -> "agora"
        delta < 3_600_000L -> "há ${delta / 60_000L} min"
        delta < 86_400_000L -> "há ${delta / 3_600_000L} h"
        else -> fmtDateTime(epochMs)
    }
}

fun humanBytes(bytes: Long): String = when {
    bytes >= 1_073_741_824L -> String.format("%.1f GB", bytes / 1_073_741_824.0)
    bytes >= 1_048_576 -> String.format("%.1f MB", bytes / 1_048_576.0)
    bytes >= 1024 -> String.format("%.1f KB", bytes / 1024.0)
    else -> "$bytes B"
}

fun humanRate(bytesPerSec: Double): String = when {
    bytesPerSec >= 1_048_576 -> String.format("%.1f MB/s", bytesPerSec / 1_048_576.0)
    bytesPerSec >= 1024 -> String.format("%.0f KB/s", bytesPerSec / 1024.0)
    else -> String.format("%.0f B/s", bytesPerSec)
}

fun humanLatency(latencyMs: Long?): String = if (latencyMs == null || latencyMs <= 0L) "—" else "$latencyMs ms"

fun humanNetwork(raw: String): String = when (raw) {
    "wifi_or_ethernet", "wifi", "ethernet" -> "Wi-Fi / Ethernet"
    "cellular" -> "Dados móveis"
    "unknown", "" -> "Desconhecida"
    else -> raw
}

fun humanTransport(id: String): String = TransportUiCatalog.labelForToggle(id) ?: id

fun transportDescription(id: String): String = TransportUiCatalog.entry(id)?.description.orEmpty()

/** Lane id (`lan:abc`, `remote:…`) → readable name. */
fun humanLane(kind: String): String = when {
    kind.startsWith("sync_p2p_lan") -> "LAN · P2P (Sync)"
    kind.startsWith("sync_p2p_ap") -> "AP · P2P (Sync)"
    kind.startsWith("lan") -> "LAN"
    kind.startsWith("ap") -> "AP"
    kind.startsWith("hub_wifi") -> "Internet · HUB (Wi-Fi)"
    kind.startsWith("hub_cellular") -> "Internet · HUB (dados móveis)"
    kind.startsWith("hub") -> "Internet · HUB"
    kind.startsWith("p2p") || kind.startsWith("remote") -> "Internet · P2P"
    kind.startsWith("wifi_direct") -> "Wi-Fi Direct"
    kind.startsWith("bluetooth") -> "Bluetooth"
    kind.isBlank() -> "—"
    else -> kind
}

/** Link → readable medium + role. Remote links ride on hub Wi-Fi but are P2P. */
fun humanLane(link: LinkDto): String = when {
    link.method == "p2p_remote" -> "Internet · P2P"
    link.method == "sync_p2p_lan" -> "LAN · P2P (Sync)"
    link.method.startsWith("sync_p2p_ap") -> "AP · P2P (Sync)"
    else -> humanLane(link.kind)
}

/** Scored lane id (`client_lan`, `hub`, …) → medium + role label. */
fun humanMethod(id: String): String = when (id) {
    "p2p_lan" -> "LAN · P2P (SDK)"
    "sync_p2p_lan" -> "LAN · P2P (Sync)"
    "client_lan" -> "LAN · Cliente/Servidor"
    "p2p_ap_pc_host" -> "AP · P2P (SDK, PC hospeda)"
    "p2p_ap_phone_host" -> "AP · P2P (SDK, celular hospeda)"
    "sync_p2p_ap_pc_host" -> "AP · P2P (Sync, PC hospeda)"
    "sync_p2p_ap_phone_host" -> "AP · P2P (Sync, celular hospeda)"
    "client_ap_pc_host" -> "AP · Cliente/Servidor (PC hospeda)"
    "client_ap_phone_host" -> "AP · Cliente/Servidor (celular hospeda)"
    "p2p_remote" -> "Internet · P2P"
    "hub" -> "Internet · HUB"
    "wifi_direct" -> "Wi-Fi Direct · P2P"
    "bluetooth" -> "Bluetooth · P2P"
    else -> id
}

fun humanReason(reason: String): String = when (reason) {
    "no_peers" -> "Nenhum dispositivo na rede"
    "hub_not_configured" -> "Hub não configurado"
    "ap_down" -> "Rede privada parada"
    "network_is_cellular" -> "Rede móvel em uso"
    "not_implemented" -> "Não implementado"
    "disabled" -> "Desabilitado"
    "wrong_network" -> "Rede incompatível"
    "" -> "Indisponível"
    else -> reason
}

fun kindLabel(kind: String): String = when (kind) {
    "image" -> "Imagem"
    "files", "file" -> "Arquivo"
    else -> "Texto"
}

fun kindIcon(kind: String): ImageVector = when (kind) {
    "image" -> AtIcons.Image
    "files", "file" -> AtIcons.File
    else -> AtIcons.Text
}

/** Best guess at the peer kind from its name; the daemon does not send it. */
fun deviceIcon(name: String): ImageVector {
    val lower = name.lowercase(Locale.ROOT)
    return when {
        listOf("phone", "celular", "moto", "cph", "sm-", "pixel", "redmi", "galaxy").any { lower.contains(it) } ->
            AtIcons.Phone
        else -> AtIcons.Laptop
    }
}

fun deviceKindLabel(name: String): String {
    val lower = name.lowercase(Locale.ROOT)
    return if (deviceIcon(name) == AtIcons.Phone) "Celular" else "Computador"
}
