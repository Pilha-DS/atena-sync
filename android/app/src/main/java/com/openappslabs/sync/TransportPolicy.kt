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

import com.openappslabs.atena.sdk.selection.MethodWeights
import com.openappslabs.atena.sdk.selection.StabilityConfig
import com.openappslabs.atena.sdk.selection.TransportMethod
import com.openappslabs.atena.sdk.selection.TransportWeights
import java.util.concurrent.ConcurrentHashMap

/**
 * Which remote transports the daemon may use. Loopback app↔daemon is always on.
 *
 * Defaults: LAN + hub-over-Wi‑Fi on; hub-over-cellular off; creating an AP
 * off (opt-in: it costs energy and drops the current Wi‑Fi on some drivers);
 * joining a peer's AP on; Wi‑Fi Direct / Bluetooth off (not implemented yet).
 */
class TransportPolicy(private val platformHostsPc: Boolean = true) {

    /** True on the Linux desktop (PC); false on Android (phone). */
    val hostsPcByDefault: Boolean get() = platformHostsPc

    private val enabled = ConcurrentHashMap<String, Boolean>().apply {
        put(ID_LAN, true)
        put(ID_SYNC_P2P_LAN, true)
        put(ID_AP_HOST, false)
        put(ID_AP_JOIN, true)
        put(ID_SYNC_P2P_AP, true)
        put(ID_HUB_WIFI, true)
        put(ID_HUB_CELLULAR, false)
        put(ID_P2P_REMOTE, true)
        put(ID_WIFI_DIRECT, false)
        put(ID_BLUETOOTH, false)
    }

    /** Scoring table, swapped atomically so a round always sees one snapshot. */
    @Volatile
    private var weightsValue: TransportWeights = TransportWeights()

    /** User override for the AP role: auto (follow toggles), host or join. */
    @Volatile
    private var apRoleOverride: String = ApAuto.ROLE_AUTO

    /** Host allowed by the role override, falling back to the transport toggle. */
    fun apHostAllowed(): Boolean = when (apRoleOverride) {
        ApAuto.ROLE_HOST -> true
        ApAuto.ROLE_JOIN -> false
        else -> enabled[ID_AP_HOST] == true
    }

    /** Join allowed by the role override, falling back to the transport toggle. */
    fun apJoinAllowed(): Boolean = when (apRoleOverride) {
        ApAuto.ROLE_JOIN -> true
        ApAuto.ROLE_HOST -> false
        else -> enabled[ID_AP_JOIN] == true
    }

    fun apRoleMode(): String = apRoleOverride

    /** Concrete role for the next auto-connect tick, or null when both are off. */
    fun apEffectiveRole(): String? = ApAuto.effectiveRole(
        mode = apRoleOverride,
        hostEnabled = enabled[ID_AP_HOST] == true,
        joinEnabled = enabled[ID_AP_JOIN] == true,
        platformDefaultHost = platformHostsPc
    )

    fun weights(): TransportWeights = weightsValue

    fun setWeights(value: TransportWeights) {
        weightsValue = value
    }

    /** Applies a partial update coming from the API and returns the new table. */
    fun updateWeights(methods: Map<String, MethodWeights>?, stability: StabilityConfig?, metricTtlMs: Long?, fastThresholdBytesPerSec: Long?): TransportWeights {
        var next = weightsValue
        if (!methods.isNullOrEmpty()) next = next.withMethods(methods)
        if (stability != null) next = next.withStability(stability)
        if (metricTtlMs != null && metricTtlMs > 0) next = next.copy(metricTtlMs = metricTtlMs)
        if (fastThresholdBytesPerSec != null && fastThresholdBytesPerSec > 0) {
            next = next.copy(fastThresholdBytesPerSec = fastThresholdBytesPerSec)
        }
        weightsValue = next
        return next
    }

    fun isEnabled(kind: LinkKind): Boolean = when (kind) {
        // The private AP is a local lane too; it follows the same toggle.
        LinkKind.LAN -> enabled[ID_LAN] == true
        LinkKind.AP -> enabled[ID_AP_HOST] == true || enabled[ID_AP_JOIN] == true
        LinkKind.HUB_WIFI -> enabled[ID_HUB_WIFI] == true
        LinkKind.HUB_CELLULAR -> enabled[ID_HUB_CELLULAR] == true
        LinkKind.WIFI_DIRECT -> enabled[ID_WIFI_DIRECT] == true
        LinkKind.BLUETOOTH -> enabled[ID_BLUETOOTH] == true
    }

    /** Per-lane toggle, finer than the link kind (AP host vs AP client). */
    fun isEnabled(method: TransportMethod): Boolean = when (method) {
        TransportMethod.P2P_LAN, TransportMethod.CLIENT_LAN -> enabled[ID_LAN] == true
        // AP methods are named after who hosts the AP. The role toggle that
        // allows the lane depends on which platform is this device: on the PC
        // "pc_host" means we host, on Android it means we joined the PC's AP.
        TransportMethod.P2P_AP_PC_HOST, TransportMethod.CLIENT_AP_PC_HOST ->
            if (platformHostsPc) apHostAllowed() else apJoinAllowed()
        TransportMethod.P2P_AP_PHONE_HOST, TransportMethod.CLIENT_AP_PHONE_HOST ->
            if (platformHostsPc) apJoinAllowed() else apHostAllowed()
        TransportMethod.SYNC_P2P_LAN -> enabled[ID_SYNC_P2P_LAN] == true
        TransportMethod.SYNC_P2P_AP_PC_HOST ->
            enabled[ID_SYNC_P2P_AP] == true &&
                (if (platformHostsPc) apHostAllowed() else apJoinAllowed())
        TransportMethod.SYNC_P2P_AP_PHONE_HOST ->
            enabled[ID_SYNC_P2P_AP] == true &&
                (if (platformHostsPc) apJoinAllowed() else apHostAllowed())
        TransportMethod.P2P_REMOTE -> enabled[ID_P2P_REMOTE] == true
        TransportMethod.HUB -> enabled[ID_HUB_WIFI] == true || enabled[ID_HUB_CELLULAR] == true
        TransportMethod.WIFI_DIRECT -> enabled[ID_WIFI_DIRECT] == true
        TransportMethod.BLUETOOTH -> enabled[ID_BLUETOOTH] == true
    }

    /** Explicit role override wins over the host/join toggles without erasing them. */
    fun applyApRoleOverride(role: String) {
        apRoleOverride = ApAuto.normalizeRole(role)
    }

    fun isEnabled(id: String): Boolean = enabled[normalizeId(id)] == true

    fun snapshot(): Map<String, Boolean> = TRANSPORT_IDS.associateWith { enabled[it] == true }

    fun apply(updates: Map<String, Boolean?>) {
        for ((raw, value) in updates) {
            if (value == null) continue
            val id = normalizeId(raw) ?: continue
            if (id !in TRANSPORT_IDS) continue
            enabled[id] = value
        }
    }

    fun loadFromCsv(csv: String?) {
        if (csv.isNullOrBlank()) return
        val wanted = csv.split(',')
            .map { it.trim().lowercase().replace('-', '_') }
            .filter { it.isNotEmpty() }
            .toSet()
        if (wanted.isEmpty()) return
        for (id in TRANSPORT_IDS) {
            enabled[id] = id in wanted || id.replace('_', '-') in wanted
        }
    }

    fun loadFromDatabase(database: Database) {
        applyApRoleOverride(database.apRoleMode())
        val raw = database.transportFlags() ?: return
        val parts = raw.split(',').map { it.trim() }.filter { it.isNotEmpty() }
        if (parts.isEmpty()) return
        for (id in TRANSPORT_IDS) {
            enabled[id] = false
        }
        for (part in parts) {
            val id = normalizeId(part) ?: continue
            enabled[id] = true
        }
    }

    fun persist(database: Database) {
        val csv = TRANSPORT_IDS.filter { enabled[it] == true }.joinToString(",")
        database.setTransportFlags(csv)
    }

    private val hostMethods: Set<TransportMethod>
        get() = if (platformHostsPc) {
            setOf(
                TransportMethod.P2P_AP_PC_HOST,
                TransportMethod.CLIENT_AP_PC_HOST,
                TransportMethod.SYNC_P2P_AP_PC_HOST
            )
        } else {
            setOf(
                TransportMethod.P2P_AP_PHONE_HOST,
                TransportMethod.CLIENT_AP_PHONE_HOST,
                TransportMethod.SYNC_P2P_AP_PHONE_HOST
            )
        }

    private val joinMethods: Set<TransportMethod>
        get() = if (platformHostsPc) {
            setOf(
                TransportMethod.P2P_AP_PHONE_HOST,
                TransportMethod.CLIENT_AP_PHONE_HOST,
                TransportMethod.SYNC_P2P_AP_PHONE_HOST
            )
        } else {
            setOf(
                TransportMethod.P2P_AP_PC_HOST,
                TransportMethod.CLIENT_AP_PC_HOST,
                TransportMethod.SYNC_P2P_AP_PC_HOST
            )
        }

    private val syncP2pApMethods: Set<TransportMethod> = setOf(
        TransportMethod.SYNC_P2P_AP_PC_HOST,
        TransportMethod.SYNC_P2P_AP_PHONE_HOST
    )

    fun toDtoList(
        connections: ConnectionManager,
        hubConfigured: Boolean,
        network: NetworkKind
    ): List<TransportDto> {
        return TRANSPORT_IDS.map { id ->
            val kind = idToKind(id)
            val enabledFlag = when (id) {
                ID_AP_HOST -> apHostAllowed()
                ID_AP_JOIN -> apJoinAllowed()
                else -> enabled[id] == true
            }
            val implemented = id in IMPLEMENTED_IDS
            val (available, reason) = when {
                !implemented -> false to "not_implemented"
                !enabledFlag -> false to "disabled"
                id == ID_LAN -> {
                    val hasPeer = connections.all().any { it.kind == LinkKind.LAN && it.available }
                    if (hasPeer) true to "ok" else false to "no_peers"
                }
                id == ID_SYNC_P2P_LAN -> {
                    val hasPeer = connections.all().any {
                        it.kind == LinkKind.LAN && it.available &&
                            it.method == TransportMethod.SYNC_P2P_LAN
                    }
                    if (hasPeer) true to "ok" else false to "no_peers"
                }
                id == ID_SYNC_P2P_AP -> {
                    val active = connections.all().any {
                        it.kind == LinkKind.AP && it.available && it.method in syncP2pApMethods
                    }
                    if (active) true to "ok" else false to "ap_down"
                }
                id == ID_AP_HOST -> {
                    val active = connections.all().any {
                        it.kind == LinkKind.AP && it.available && it.method in hostMethods
                    }
                    if (active) true to "ok" else false to "ap_down"
                }
                id == ID_AP_JOIN -> {
                    val active = connections.all().any {
                        it.kind == LinkKind.AP && it.available && it.method in joinMethods
                    }
                    if (active) true to "ok" else false to "ap_down"
                }
                id == ID_P2P_REMOTE -> when {
                    !hubConfigured -> false to "hub_not_configured"
                    network == NetworkKind.CELLULAR -> false to "network_is_cellular"
                    else -> true to "ok"
                }
                id == ID_HUB_WIFI -> when {
                    !hubConfigured -> false to "hub_not_configured"
                    network == NetworkKind.CELLULAR -> false to "network_is_cellular"
                    else -> true to "ok"
                }
                id == ID_HUB_CELLULAR -> when {
                    !hubConfigured -> false to "hub_not_configured"
                    network != NetworkKind.CELLULAR -> false to "network_not_cellular"
                    else -> true to "ok"
                }
                else -> false to "not_implemented"
            }
            val spec = TransportCatalog.entryForId(id)
            TransportDto(
                id = id,
                enabled = enabledFlag,
                available = available && enabledFlag,
                reason = reason,
                implemented = implemented,
                legacy = id == ID_HUB_WIFI || id == ID_HUB_CELLULAR,
                medium = spec?.medium?.id.orEmpty(),
                role = spec?.role?.id.orEmpty(),
                mediumLabel = spec?.medium?.label.orEmpty(),
                roleLabel = spec?.role?.label.orEmpty(),
                label = spec?.label ?: id
            )
        }
    }

    companion object {
        const val ID_LAN = "lan"
        const val ID_SYNC_P2P_LAN = "sync_p2p_lan"
        const val ID_AP_HOST = "ap_host"
        const val ID_AP_JOIN = "ap_join"
        const val ID_SYNC_P2P_AP = "sync_p2p_ap"
        const val ID_HUB_WIFI = "hub_wifi"
        const val ID_HUB_CELLULAR = "hub_cellular"
        const val ID_P2P_REMOTE = "p2p_remote"
        const val ID_WIFI_DIRECT = "wifi_direct"
        const val ID_BLUETOOTH = "bluetooth"

        val TRANSPORT_IDS = listOf(
            ID_LAN, ID_SYNC_P2P_LAN, ID_AP_HOST, ID_AP_JOIN, ID_SYNC_P2P_AP,
            ID_HUB_WIFI, ID_HUB_CELLULAR, ID_P2P_REMOTE, ID_WIFI_DIRECT, ID_BLUETOOTH
        )

        private val IMPLEMENTED_IDS = setOf(
            ID_LAN, ID_SYNC_P2P_LAN, ID_AP_HOST, ID_AP_JOIN, ID_SYNC_P2P_AP,
            ID_HUB_WIFI, ID_HUB_CELLULAR, ID_P2P_REMOTE
        )

        fun normalizeId(raw: String): String? {
            val id = raw.trim().lowercase().replace('-', '_')
            return if (id in TRANSPORT_IDS) id else null
        }

        fun idToKind(id: String): LinkKind? = when (id) {
            ID_LAN, ID_SYNC_P2P_LAN -> LinkKind.LAN
            ID_AP_HOST, ID_AP_JOIN, ID_SYNC_P2P_AP -> LinkKind.AP
            ID_HUB_WIFI -> LinkKind.HUB_WIFI
            ID_HUB_CELLULAR -> LinkKind.HUB_CELLULAR
            ID_P2P_REMOTE -> LinkKind.HUB_WIFI
            ID_WIFI_DIRECT -> LinkKind.WIFI_DIRECT
            ID_BLUETOOTH -> LinkKind.BLUETOOTH
            else -> null
        }
    }
}

enum class NetworkKind {
    WIFI_OR_ETHERNET,
    CELLULAR,
    UNKNOWN
}

/** Detects metered/cellular networks on Android. */
object NetworkDetector {
    @Volatile
    private var appContext: android.content.Context? = null

    fun bind(context: android.content.Context) {
        appContext = context.applicationContext
    }

    fun current(): NetworkKind {
        val context = appContext ?: return NetworkKind.WIFI_OR_ETHERNET
        val cm = context.getSystemService(android.content.Context.CONNECTIVITY_SERVICE)
            as? android.net.ConnectivityManager ?: return NetworkKind.UNKNOWN
        val network = cm.activeNetwork ?: return NetworkKind.UNKNOWN
        val caps = cm.getNetworkCapabilities(network) ?: return NetworkKind.UNKNOWN
        return when {
            caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR) ->
                NetworkKind.CELLULAR
            caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_METERED) ->
                NetworkKind.WIFI_OR_ETHERNET
            caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) ||
                caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_ETHERNET) ->
                NetworkKind.WIFI_OR_ETHERNET
            else -> NetworkKind.UNKNOWN
        }
    }
}
