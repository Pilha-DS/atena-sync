/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Atena Sync
 */

package com.openappslabs.sync.ui

/**
 * Same medium → role taxonomy exposed by the daemon (`TransportCatalog` in
 * `shared/`), mirrored here because the desktop console is a standalone UI
 * that talks to the daemon only over HTTP.
 */
data class TransportUiEntry(
    val id: String,
    val toggleId: String?,
    val title: String,
    val description: String,
    val implemented: Boolean = true,
    /** Lane ids (`client_lan`, `hub`, …) that belong to this row. */
    val methods: List<String> = emptyList(),
    /** Link kinds (`lan`, `ap`, `hub_wifi`, …) that belong to this row. */
    val linkKinds: List<String> = emptyList(),
    val excludeMethods: List<String> = emptyList()
) {
    fun matchesLink(kind: String, method: String): Boolean {
        val normalized = method.trim().lowercase().replace('-', '_')
        if (normalized.isNotBlank() && normalized in excludeMethods) return false
        if (methods.isNotEmpty() && normalized.isNotBlank() && normalized !in methods) return false
        if (linkKinds.isNotEmpty() && kind !in linkKinds) return false
        if (normalized.isBlank() && linkKinds.isEmpty()) return false
        return methods.isNotEmpty() || linkKinds.isNotEmpty()
    }
}

data class TransportUiGroup(
    val mediumId: String,
    val title: String,
    val description: String,
    val entries: List<TransportUiEntry>
)

object TransportUiCatalog {

    private const val ID_LAN = "lan"
    private const val ID_AP_HOST = "ap_host"
    private const val ID_AP_JOIN = "ap_join"
    private const val ID_HUB_WIFI = "hub_wifi"
    private const val ID_HUB_CELLULAR = "hub_cellular"
    private const val ID_P2P_REMOTE = "p2p_remote"
    private const val ID_SYNC_P2P_LAN = "sync_p2p_lan"
    private const val ID_SYNC_P2P_AP = "sync_p2p_ap"
    private const val ID_WIFI_DIRECT = "wifi_direct"
    private const val ID_BLUETOOTH = "bluetooth"

    private val PHONE_HOST_METHODS = listOf("client_ap_phone_host")
    private val SYNC_P2P_AP_METHODS = listOf("sync_p2p_ap_pc_host", "sync_p2p_ap_phone_host")

    val groups: List<TransportUiGroup> = listOf(
        TransportUiGroup(
            mediumId = "lan",
            title = "LAN",
            description = "Mesma rede local, por Wi-Fi ou cabo.",
            entries = listOf(
                TransportUiEntry(
                    id = ID_SYNC_P2P_LAN,
                    toggleId = ID_SYNC_P2P_LAN,
                    title = "P2P",
                    description = "Conexão direta ponto a ponto do Sync na mesma rede, por Wi-Fi ou cabo.",
                    methods = listOf("sync_p2p_lan"),
                    linkKinds = listOf("lan")
                ),
                TransportUiEntry(
                    id = ID_LAN,
                    toggleId = ID_LAN,
                    title = "Cliente/Servidor",
                    description = "O daemon sincroniza com outros dispositivos na mesma rede, por Wi-Fi ou cabo.",
                    methods = listOf("client_lan"),
                    linkKinds = listOf("lan")
                )
            )
        ),
        TransportUiGroup(
            mediumId = "ap",
            title = "AP",
            description = "Rede privada criada por um dos dispositivos.",
            entries = listOf(
                TransportUiEntry(
                    id = ID_SYNC_P2P_AP,
                    toggleId = ID_SYNC_P2P_AP,
                    title = "P2P",
                    description = "Conexão direta ponto a ponto do Sync na rede privada.",
                    methods = SYNC_P2P_AP_METHODS,
                    linkKinds = listOf("ap")
                ),
                TransportUiEntry(
                    id = ID_AP_HOST,
                    toggleId = ID_AP_HOST,
                    title = "Cliente/Servidor · hospedar",
                    description = "Este aparelho hospeda uma rede privada para o outro lado entrar.",
                    excludeMethods = PHONE_HOST_METHODS + SYNC_P2P_AP_METHODS +
                        listOf("p2p_ap_pc_host", "p2p_ap_phone_host"),
                    linkKinds = listOf("ap")
                ),
                TransportUiEntry(
                    id = ID_AP_JOIN,
                    toggleId = ID_AP_JOIN,
                    title = "Cliente/Servidor · conectar",
                    description = "Entra na rede privada hospedada pelo PC, sem digitar senha.",
                    methods = PHONE_HOST_METHODS,
                    linkKinds = listOf("ap")
                )
            )
        ),
        TransportUiGroup(
            mediumId = "internet",
            title = "Internet",
            description = "Fora da rede local, pela internet.",
            entries = listOf(
                TransportUiEntry(
                    id = ID_P2P_REMOTE,
                    toggleId = ID_P2P_REMOTE,
                    title = "P2P",
                    description = "Conexão direta pela internet entre os dispositivos (rendezvous pelo hub).",
                    methods = listOf("p2p_remote"),
                    linkKinds = listOf("hub_wifi", "hub_cellular", "p2p_remote", "p2p")
                ),
                TransportUiEntry(
                    id = "internet_client",
                    toggleId = null,
                    title = "Cliente/Servidor",
                    description = "Ainda não disponível: não há rota cliente/servidor direta pela internet; use P2P ou HUB.",
                    implemented = false
                ),
                TransportUiEntry(
                    id = ID_HUB_WIFI,
                    toggleId = ID_HUB_WIFI,
                    title = "HUB · Wi-Fi",
                    description = "Passa pelo hub pela internet quando a rede local não alcança.",
                    methods = listOf("hub"),
                    linkKinds = listOf("hub_wifi")
                ),
                TransportUiEntry(
                    id = ID_HUB_CELLULAR,
                    toggleId = ID_HUB_CELLULAR,
                    title = "HUB · dados móveis",
                    description = "Usa dados móveis para alcançar o hub; consome sua franquia.",
                    methods = listOf("hub"),
                    linkKinds = listOf("hub_cellular")
                )
            )
        ),
        TransportUiGroup(
            mediumId = "wifi_direct",
            title = "Wi-Fi Direct",
            description = "Conexão direta por Wi-Fi, sem roteador.",
            entries = listOf(
                TransportUiEntry(
                    id = ID_WIFI_DIRECT,
                    toggleId = ID_WIFI_DIRECT,
                    title = "P2P",
                    description = "Conexão direta por Wi-Fi, sem roteador.",
                    implemented = false,
                    methods = listOf("wifi_direct"),
                    linkKinds = listOf("wifi_direct")
                )
            )
        ),
        TransportUiGroup(
            mediumId = "bluetooth",
            title = "Bluetooth",
            description = "Conexão direta por Bluetooth.",
            entries = listOf(
                TransportUiEntry(
                    id = ID_BLUETOOTH,
                    toggleId = ID_BLUETOOTH,
                    title = "P2P",
                    description = "Conexão direta por Bluetooth.",
                    implemented = false,
                    methods = listOf("bluetooth"),
                    linkKinds = listOf("bluetooth")
                )
            )
        )
    )

    private val byId: Map<String, TransportUiEntry> = groups.flatMap { it.entries }.associateBy { it.id }

    fun entry(id: String): TransportUiEntry? = byId[id]

    /** Label combining medium and role, e.g. `LAN · Cliente/Servidor`. */
    fun labelForToggle(id: String): String? {
        val entry = byId[id] ?: return null
        val group = groups.firstOrNull { g -> g.entries.any { it.id == entry.id } } ?: return entry.title
        return "${group.title} · ${entry.title}"
    }
}

object TransportUiStatus {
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

    fun label(code: String): String = when (code) {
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

fun transportUiStatus(
    entry: TransportUiEntry,
    daemonImplemented: Boolean?,
    enabled: Boolean?,
    available: Boolean?,
    reason: String?,
    hasAvailableLink: Boolean,
    linkInUse: Boolean
): String {
    if (!entry.implemented) {
        return if (entry.toggleId == null) TransportUiStatus.NOT_AVAILABLE else TransportUiStatus.NOT_IMPLEMENTED
    }
    if (daemonImplemented == false) return TransportUiStatus.NOT_IMPLEMENTED
    if (enabled == false) return TransportUiStatus.DISABLED
    if (linkInUse) return TransportUiStatus.IN_USE
    if (hasAvailableLink) return TransportUiStatus.CONNECTED
    if (available == true) return TransportUiStatus.AVAILABLE
    return when (reason) {
        "ap_down" -> TransportUiStatus.AP_DOWN
        "no_peers" -> TransportUiStatus.NO_PEERS
        "hub_not_configured" -> TransportUiStatus.HUB_NOT_CONFIGURED
        "network_is_cellular" -> TransportUiStatus.NETWORK_IS_CELLULAR
        "network_not_cellular" -> TransportUiStatus.NETWORK_NOT_CELLULAR
        else -> TransportUiStatus.UNAVAILABLE
    }
}
