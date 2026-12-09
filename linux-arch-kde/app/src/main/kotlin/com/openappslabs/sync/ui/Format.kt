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

fun humanTransport(id: String): String = when (id) {
    "lan" -> "Rede local"
    "ap_host" -> "Hospedar rede privada"
    "ap_join" -> "Conectar à rede privada"
    "hub_wifi" -> "Hub via Wi-Fi"
    "hub_cellular" -> "Hub via dados móveis"
    "p2p_remote" -> "Direto pela internet"
    "wifi_direct" -> "Wi-Fi Direct"
    "bluetooth" -> "Bluetooth"
    else -> id
}

fun transportDescription(id: String): String = when (id) {
    "lan" -> "Conexão direta na mesma rede, por Wi-Fi ou cabo."
    "ap_host" -> "Cria uma rede privada neste dispositivo para o outro entrar."
    "ap_join" -> "Entra na rede privada criada pelo outro dispositivo."
    "hub_wifi" -> "Passa pelo servidor quando a rede local não alcança."
    "hub_cellular" -> "Usa dados móveis para falar com o servidor."
    "p2p_remote" -> "Conexão direta entre os dispositivos pela internet."
    "wifi_direct" -> "Ainda não implementado neste daemon."
    "bluetooth" -> "Ainda não implementado neste daemon."
    else -> ""
}

/** Lane id (`lan:abc`, `hub:…`) → readable name. */
fun humanLane(kind: String): String = when {
    kind.startsWith("lan") -> "Rede local"
    kind.startsWith("ap") -> "Rede privada"
    kind.startsWith("hub") -> "Hub"
    kind.startsWith("p2p") -> "Direto pela internet"
    kind.isBlank() -> "—"
    else -> kind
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
