/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Atena Sync
 *
 * Atena Sync is free software: you can redistribute it and/or modify it under the terms of the
 * GNU General Public License as published by the Free Software Foundation, either version 3 of the License, or (at your option) any later version.
 *
 * Atena Sync is distributed in the hope that it will be useful, but WITHOUT ANY WARRANTY;
 * without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 * See the GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License along with Atena Sync.
 * If not, see <https://www.gnu.org/licenses/>.
 */

package com.openappslabs.sync

import com.openappslabs.atena.sdk.selection.TransportMedium
import com.openappslabs.atena.sdk.selection.TransportMethod
import com.openappslabs.atena.sdk.selection.TransportRole

/**
 * One row inside a medium group: how the two sides communicate
 * (`P2P`, `Cliente/Servidor`, `HUB`) plus the daemon toggle that controls it,
 * when there is one.
 *
 * [toggleId] is null only for rows the daemon cannot control yet (internet
 * client/server, not implemented). Embedded SDK transports live inside each
 * app and are intentionally not listed here.
 */
data class TransportEntrySpec(
    val id: String,
    val title: String,
    val description: String,
    val medium: TransportMedium,
    val role: TransportRole,
    val toggleId: String?,
    val implemented: Boolean = true,
    /** Links that belong to this row, matched by method and/or kind. */
    val methods: List<TransportMethod> = emptyList(),
    val linkKinds: List<String> = emptyList(),
    val excludeMethods: List<TransportMethod> = emptyList()
) {
    /** Full label shown in diagnostics, e.g. `LAN · Cliente/Servidor`. */
    val label: String get() = "${medium.label} · $title"

    fun matchesLink(kind: String, method: String): Boolean {
        val parsed = TransportMethod.fromId(method)
        if (parsed != null && parsed in excludeMethods) return false
        if (methods.isNotEmpty() && parsed != null && parsed !in methods) return false
        if (linkKinds.isNotEmpty() && kind !in linkKinds) return false
        if (parsed == null && linkKinds.isEmpty()) return false
        return methods.isNotEmpty() || linkKinds.isNotEmpty()
    }
}

data class TransportGroupSpec(
    val medium: TransportMedium,
    val title: String,
    val description: String,
    val entries: List<TransportEntrySpec>
)

/** Status codes returned by [transportEntryStatus]; UIs map them to text/tone. */
object TransportStatus {
    const val IN_USE = "in_use"
    const val CONNECTED = "connected"
    const val AVAILABLE = "available"
    const val DISABLED = "disabled"
    const val NOT_IMPLEMENTED = "not_implemented"
    const val NOT_AVAILABLE = "not_available"
    const val AP_DOWN = "ap_down"
    const val NO_PEERS = "no_peers"
    const val HUB_NOT_CONFIGURED = "hub_not_configured"
    const val NETWORK_IS_CELLULAR = "network_is_cellular"
    const val NETWORK_NOT_CELLULAR = "network_not_cellular"
    const val UNAVAILABLE = "unavailable"

    fun human(code: String): String = when (code) {
        IN_USE -> "Em uso"
        CONNECTED -> "Conectado"
        AVAILABLE -> "Disponível"
        DISABLED -> "Desabilitado"
        NOT_IMPLEMENTED -> "Não implementado"
        NOT_AVAILABLE -> "Não disponível"
        AP_DOWN -> "Rede privada desligada"
        NO_PEERS -> "Aguardando dispositivo"
        HUB_NOT_CONFIGURED -> "Hub não configurado"
        NETWORK_IS_CELLULAR -> "Bloqueado em dados móveis"
        NETWORK_NOT_CELLULAR -> "Só em dados móveis"
        else -> "Indisponível"
    }
}

/**
 * Transport taxonomy in the order shown to the user:
 * medium first, then the role inside that medium.
 */
object TransportCatalog {

    private val LAN_P2P = TransportEntrySpec(
        id = TransportPolicy.ID_SYNC_P2P_LAN,
        title = "P2P",
        description = "Conexão direta ponto a ponto do Sync na mesma rede, por Wi-Fi ou cabo.",
        medium = TransportMedium.LAN,
        role = TransportRole.P2P,
        toggleId = TransportPolicy.ID_SYNC_P2P_LAN,
        methods = listOf(TransportMethod.SYNC_P2P_LAN),
        linkKinds = listOf("lan")
    )

    private val LAN_CLIENT = TransportEntrySpec(
        id = "lan",
        title = "Cliente/Servidor",
        description = "O daemon sincroniza com outros dispositivos na mesma rede, por Wi-Fi ou cabo.",
        medium = TransportMedium.LAN,
        role = TransportRole.CLIENT_SERVER,
        toggleId = TransportPolicy.ID_LAN,
        methods = listOf(TransportMethod.CLIENT_LAN),
        linkKinds = listOf("lan")
    )

    private val AP_P2P = TransportEntrySpec(
        id = TransportPolicy.ID_SYNC_P2P_AP,
        title = "P2P",
        description = "Conexão direta ponto a ponto do Sync na rede privada.",
        medium = TransportMedium.AP,
        role = TransportRole.P2P,
        toggleId = TransportPolicy.ID_SYNC_P2P_AP,
        methods = listOf(
            TransportMethod.SYNC_P2P_AP_PC_HOST,
            TransportMethod.SYNC_P2P_AP_PHONE_HOST
        ),
        linkKinds = listOf("ap")
    )

    private val AP_HOST = TransportEntrySpec(
        id = TransportPolicy.ID_AP_HOST,
        title = "Cliente/Servidor · hospedar",
        description = "Este aparelho hospeda uma rede privada para o outro lado entrar.",
        medium = TransportMedium.AP,
        role = TransportRole.CLIENT_SERVER,
        toggleId = TransportPolicy.ID_AP_HOST,
        excludeMethods = listOf(
            TransportMethod.CLIENT_AP_PHONE_HOST,
            TransportMethod.P2P_AP_PC_HOST,
            TransportMethod.P2P_AP_PHONE_HOST,
            TransportMethod.SYNC_P2P_AP_PC_HOST,
            TransportMethod.SYNC_P2P_AP_PHONE_HOST
        ),
        linkKinds = listOf("ap")
    )

    private val AP_JOIN = TransportEntrySpec(
        id = TransportPolicy.ID_AP_JOIN,
        title = "Cliente/Servidor · conectar",
        description = "Entra na rede privada hospedada pelo PC, sem digitar senha.",
        medium = TransportMedium.AP,
        role = TransportRole.CLIENT_SERVER,
        toggleId = TransportPolicy.ID_AP_JOIN,
        methods = listOf(TransportMethod.CLIENT_AP_PHONE_HOST),
        linkKinds = listOf("ap")
    )

    private val INTERNET_P2P = TransportEntrySpec(
        id = TransportPolicy.ID_P2P_REMOTE,
        title = "P2P",
        description = "Conexão direta pela internet entre os dispositivos (rendezvous pelo hub).",
        medium = TransportMedium.INTERNET,
        role = TransportRole.P2P,
        toggleId = TransportPolicy.ID_P2P_REMOTE,
        methods = listOf(TransportMethod.P2P_REMOTE),
        linkKinds = listOf("hub_wifi", "hub_cellular", "p2p_remote", "p2p")
    )

    private val INTERNET_CLIENT = TransportEntrySpec(
        id = "internet_client",
        title = "Cliente/Servidor",
        description = "Ainda não disponível: não há rota cliente/servidor direta pela internet; use P2P ou HUB.",
        medium = TransportMedium.INTERNET,
        role = TransportRole.CLIENT_SERVER,
        toggleId = null,
        implemented = false
    )

    private val HUB_WIFI = TransportEntrySpec(
        id = TransportPolicy.ID_HUB_WIFI,
        title = "HUB · Wi-Fi",
        description = "Passa pelo hub pela internet quando a rede local não alcança.",
        medium = TransportMedium.INTERNET,
        role = TransportRole.HUB,
        toggleId = TransportPolicy.ID_HUB_WIFI,
        methods = listOf(TransportMethod.HUB),
        linkKinds = listOf("hub_wifi")
    )

    private val HUB_CELLULAR = TransportEntrySpec(
        id = TransportPolicy.ID_HUB_CELLULAR,
        title = "HUB · dados móveis",
        description = "Usa dados móveis para alcançar o hub; consome sua franquia.",
        medium = TransportMedium.INTERNET,
        role = TransportRole.HUB,
        toggleId = TransportPolicy.ID_HUB_CELLULAR,
        methods = listOf(TransportMethod.HUB),
        linkKinds = listOf("hub_cellular")
    )

    private val WIFI_DIRECT = TransportEntrySpec(
        id = TransportPolicy.ID_WIFI_DIRECT,
        title = "P2P",
        description = "Conexão direta por Wi-Fi, sem roteador.",
        medium = TransportMedium.WIFI_DIRECT,
        role = TransportRole.P2P,
        toggleId = TransportPolicy.ID_WIFI_DIRECT,
        implemented = false,
        methods = listOf(TransportMethod.WIFI_DIRECT),
        linkKinds = listOf("wifi_direct")
    )

    private val BLUETOOTH = TransportEntrySpec(
        id = TransportPolicy.ID_BLUETOOTH,
        title = "P2P",
        description = "Conexão direta por Bluetooth.",
        medium = TransportMedium.BLUETOOTH,
        role = TransportRole.P2P,
        toggleId = TransportPolicy.ID_BLUETOOTH,
        implemented = false,
        methods = listOf(TransportMethod.BLUETOOTH),
        linkKinds = listOf("bluetooth")
    )

    val groups: List<TransportGroupSpec> = listOf(
        TransportGroupSpec(
            medium = TransportMedium.LAN,
            title = TransportMedium.LAN.label,
            description = "Mesma rede local, por Wi-Fi ou cabo.",
            entries = listOf(LAN_P2P, LAN_CLIENT)
        ),
        TransportGroupSpec(
            medium = TransportMedium.AP,
            title = TransportMedium.AP.label,
            description = "Rede privada criada por um dos dispositivos.",
            entries = listOf(AP_P2P, AP_HOST, AP_JOIN)
        ),
        TransportGroupSpec(
            medium = TransportMedium.INTERNET,
            title = TransportMedium.INTERNET.label,
            description = "Fora da rede local, pela internet.",
            entries = listOf(INTERNET_P2P, INTERNET_CLIENT, HUB_WIFI, HUB_CELLULAR)
        ),
        TransportGroupSpec(
            medium = TransportMedium.WIFI_DIRECT,
            title = TransportMedium.WIFI_DIRECT.label,
            description = "Conexão direta por Wi-Fi, sem roteador.",
            entries = listOf(WIFI_DIRECT)
        ),
        TransportGroupSpec(
            medium = TransportMedium.BLUETOOTH,
            title = TransportMedium.BLUETOOTH.label,
            description = "Conexão direta por Bluetooth.",
            entries = listOf(BLUETOOTH)
        )
    )

    val entries: List<TransportEntrySpec> = groups.flatMap { it.entries }

    fun entryForId(id: String): TransportEntrySpec? = entries.firstOrNull { it.id == id }

    /** Readable label for a legacy transport toggle id (`lan`, `hub_wifi`, …). */
    fun labelForToggle(id: String): String? = entryForId(id)?.label
}

/**
 * Resolves the UI status of one transport row from the daemon snapshot.
 * Kept here so Android and the Linux desktop never drift apart.
 */
fun transportEntryStatus(
    spec: TransportEntrySpec,
    daemonImplemented: Boolean? = null,
    enabled: Boolean? = null,
    available: Boolean? = null,
    reason: String? = null,
    hasAvailableLink: Boolean = false,
    linkInUse: Boolean = false
): String {
    if (!spec.implemented) {
        return if (spec.toggleId == null) TransportStatus.NOT_AVAILABLE else TransportStatus.NOT_IMPLEMENTED
    }
    if (daemonImplemented == false) return TransportStatus.NOT_IMPLEMENTED
    if (enabled == false) return TransportStatus.DISABLED
    if (linkInUse) return TransportStatus.IN_USE
    if (hasAvailableLink) return TransportStatus.CONNECTED
    if (available == true) return TransportStatus.AVAILABLE
    return when (reason) {
        "ap_down" -> TransportStatus.AP_DOWN
        "no_peers" -> TransportStatus.NO_PEERS
        "hub_not_configured" -> TransportStatus.HUB_NOT_CONFIGURED
        "network_is_cellular" -> TransportStatus.NETWORK_IS_CELLULAR
        "network_not_cellular" -> TransportStatus.NETWORK_NOT_CELLULAR
        else -> TransportStatus.UNAVAILABLE
    }
}
