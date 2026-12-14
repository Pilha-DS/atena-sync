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
import com.openappslabs.atena.sdk.selection.TransportCandidate
import com.openappslabs.atena.sdk.selection.TransportChoice
import com.openappslabs.atena.sdk.selection.TransportFacts
import com.openappslabs.atena.sdk.selection.TransportMethod
import com.openappslabs.atena.sdk.selection.TransportPlan
import com.openappslabs.atena.sdk.selection.TransportSelector
import com.openappslabs.atena.sdk.selection.TransportWeights
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.min
import kotlin.math.pow

enum class LinkKind {
    /** Peer reachable over the shared router/Wi‑Fi network. */
    LAN,
    /** Peer reachable over the daemon-hosted private AP (10.42.0.x). */
    AP,
    WIFI_DIRECT,
    BLUETOOTH,
    HUB_WIFI,
    HUB_CELLULAR
}

enum class SyncOperation {
    /** Light text/notes/agenda sync — may fall back to hub. */
    JOTTER_TEXT,
    /** Heavy media — never uses cellular hub paths. */
    HEAVY
}

/**
 * Traffic counters for one direction of a link. Kept immutable so the map can
 * be swapped atomically under `ConcurrentHashMap.compute`.
 */
data class DirectionStats(
    val bytes: Long = 0L,
    val items: Long = 0L,
    val latencyMs: Long? = null,
    val lastOkAt: Long = 0L,
    val lastFailAt: Long = 0L,
    val failures: Int = 0,
    /** Smoothed transfer rate (bytes/s) measured from consecutive hops. */
    val bytesPerSec: Double = 0.0,
    /** Timestamp of the last measurement, used to derive the next rate. */
    val sampledAt: Long = 0L
) {
    /** The most recent attempt for this direction succeeded. */
    val ok: Boolean get() = lastOkAt > 0L && lastOkAt >= lastFailAt

    fun toDto(): DirectionDto = DirectionDto(
        ok = ok,
        latencyMs = latencyMs,
        bytes = bytes,
        items = items,
        failures = failures,
        lastAt = maxOf(lastOkAt, lastFailAt),
        bytesPerSec = bytesPerSec
    )

    /**
     * Adds traffic and updates the rate. A single huge payload after an idle
     * period would look absurd, so samples older than [RATE_WINDOW_MS] are
     * discarded and the new rate starts from scratch.
     */
    fun plusTraffic(
        bytesDelta: Long,
        itemsDelta: Long,
        latencyMs: Long?,
        nowMs: Long
    ): DirectionStats {
        val elapsed = nowMs - sampledAt
        val instant = if (bytesDelta > 0 && elapsed in 1..RATE_WINDOW_MS) {
            bytesDelta * 1_000.0 / elapsed
        } else {
            0.0
        }
        val smoothed = when {
            instant <= 0.0 -> bytesPerSec
            bytesPerSec <= 0.0 -> instant
            else -> bytesPerSec * RATE_DECAY + instant * (1.0 - RATE_DECAY)
        }
        return copy(
            bytes = this.bytes + bytesDelta,
            items = this.items + itemsDelta,
            latencyMs = latencyMs ?: this.latencyMs,
            lastOkAt = nowMs,
            failures = this.failures,
            bytesPerSec = smoothed,
            sampledAt = nowMs
        )
    }

    private companion object {
        /** Gaps longer than this are treated as "new measurement". */
        const val RATE_WINDOW_MS = 30_000L
        /** Weight of the previous estimate; 0.65 keeps the value stable. */
        const val RATE_DECAY = 0.65
    }
}

data class LinkCandidate(
    val id: String,
    val kind: LinkKind,
    val available: Boolean,
    val latencyMs: Long? = null,
    val successCount: Long = 0,
    val failCount: Long = 0,
    val consecutiveFailures: Int = 0,
    /** Epoch ms of the last attempt; drives the selector backoff. */
    val lastAttemptAt: Long = 0L,
    /** Epoch ms; while now < nextProbeAt the link stays out of the ladder. */
    val nextProbeAt: Long = 0L,
    val batteryImpact: Int = 0,
    val label: String = "",
    val peerHost: String? = null,
    val peerPort: Int? = null,
    val peerDeviceId: String? = null,
    /** Lane identity; when null it is derived from [kind]. */
    val transport: TransportMethod? = null,
    /** True when using this lane would drop the Wi-Fi we are connected to. */
    val losesWifi: Boolean = false,
    /** Interface the lane leaves through, for diagnostics. */
    val interfaceName: String? = null,
    /** local → peer */
    val outbound: DirectionStats = DirectionStats(),
    /** peer → local */
    val inbound: DirectionStats = DirectionStats()
) {
    /** The scored lane this link belongs to. */
    val method: TransportMethod
        get() = transport ?: when (kind) {
            LinkKind.LAN -> TransportMethod.CLIENT_LAN
            // The daemon hosts the AP in the PC→phone direction; Etapa 3 sets
            // the explicit method when the role is known.
            LinkKind.AP -> TransportMethod.CLIENT_AP_PC_HOST
            LinkKind.HUB_WIFI, LinkKind.HUB_CELLULAR -> TransportMethod.HUB
            LinkKind.WIFI_DIRECT -> TransportMethod.WIFI_DIRECT
            LinkKind.BLUETOOTH -> TransportMethod.BLUETOOTH
        }

    /** When the last goodput sample was taken (0 = never). */
    val measuredAt: Long
        get() = maxOf(outbound.sampledAt, inbound.sampledAt)

    val stability: Double
        get() {
            val total = successCount + failCount
            if (total == 0L) return 1.0
            return successCount.toDouble() / total.toDouble()
        }

    /** Ladder tier: lower is tried first. */
    val tier: Int
        get() = when (kind) {
            LinkKind.LAN -> 0
            LinkKind.AP -> 0
            LinkKind.WIFI_DIRECT -> 1
            LinkKind.BLUETOOTH -> 2
            LinkKind.HUB_WIFI -> 3
            LinkKind.HUB_CELLULAR -> 4
        }

    /** Lower is cheaper (kept for API DTO compatibility). */
    val cost: Int
        get() = when (kind) {
            LinkKind.LAN -> 0
            LinkKind.AP -> 0
            LinkKind.WIFI_DIRECT -> 1
            LinkKind.BLUETOOTH -> 2
            LinkKind.HUB_WIFI -> 8
            LinkKind.HUB_CELLULAR -> 100
        }

    /**
     * Observed goodput for the link, in bytes/s. The slower direction limits
     * the path, so we take the minimum when both were measured. Choosing on
     * this at runtime is what decides LAN vs private AP per device.
     */
    val throughputBytesPerSec: Double
        get() {
            val out = outbound.bytesPerSec
            val inbound = inbound.bytesPerSec
            return when {
                out > 0 && inbound > 0 -> minOf(out, inbound)
                else -> maxOf(out, inbound)
            }
        }

    /** Both directions confirmed working (or inbound not measured yet). */
    val bidirectional: Boolean
        get() = outbound.ok && (inbound.ok || inbound.sampledAt == 0L)

    fun score(): Double? {
        if (!available) return null
        val latencyScore = latencyMs?.let { 1_000.0 / (1_000.0 + it) } ?: 0.5
        val batteryPenalty = batteryImpact / 100.0
        // 1 MB/s ≈ 8 points, capped so a fast hub cannot beat a local link.
        val rateScore = (throughputBytesPerSec / 131_072.0).coerceAtMost(20.0)
        return (100.0 - cost * 10.0) + latencyScore * 20.0 + stability * 10.0 - batteryPenalty + rateScore
    }

    fun toDto(): LinkDto = LinkDto(
        id = id,
        kind = kind.name.lowercase(),
        available = available,
        latencyMs = latencyMs,
        stability = stability,
        cost = cost,
        batteryImpact = batteryImpact,
        label = label,
        score = score() ?: -1.0,
        method = method.id,
        peerDeviceId = peerDeviceId,
        directions = DirectionsDto(
            outbound = outbound.toDto(),
            inbound = inbound.toDto()
        )
    )
}

/**
 * Ranks transports with a lexicographic ladder: tier, then latency.
 * Failures apply exponential backoff via [LinkCandidate.nextProbeAt].
 */
class ConnectionManager(
    private val policy: TransportPolicy = TransportPolicy(),
    private val weights: () -> TransportWeights = { TransportWeights() },
    private val selector: TransportSelector = TransportSelector(weights)
) {

    private val links = ConcurrentHashMap<String, LinkCandidate>()

    /** Called whenever the selector moves a peer to another lane. */
    @Volatile
    var onSwitch: ((TransportPlan) -> Unit)? = null

    fun policy(): TransportPolicy = policy

    fun upsert(link: LinkCandidate) {
        val existing = links[link.id]
        links[link.id] = if (existing == null) {
            link
        } else {
            link.copy(
                successCount = existing.successCount,
                failCount = existing.failCount,
                consecutiveFailures = existing.consecutiveFailures,
                lastAttemptAt = existing.lastAttemptAt,
                nextProbeAt = existing.nextProbeAt,
                latencyMs = link.latencyMs ?: existing.latencyMs,
                outbound = existing.outbound,
                inbound = existing.inbound
            )
        }
    }

    fun remove(id: String) {
        links.remove(id)
    }

    /** Registers both the Cliente/Servidor and the Sync P2P lane for a LAN peer. */
    fun upsertLanPeer(
        peerDeviceId: String,
        host: String,
        port: Int,
        label: String,
        batteryImpact: Int = 5
    ) {
        upsert(
            LinkCandidate(
                id = lanId(peerDeviceId),
                kind = LinkKind.LAN,
                available = true,
                label = label,
                peerHost = host,
                peerPort = port,
                peerDeviceId = peerDeviceId,
                batteryImpact = batteryImpact
            )
        )
        upsert(
            LinkCandidate(
                id = p2pLanId(peerDeviceId),
                kind = LinkKind.LAN,
                available = true,
                label = label,
                peerHost = host,
                peerPort = port,
                peerDeviceId = peerDeviceId,
                transport = TransportMethod.SYNC_P2P_LAN,
                batteryImpact = batteryImpact
            )
        )
    }

    /** Registers both the Cliente/Servidor and the Sync P2P lane for an AP peer. */
    fun upsertApPeer(
        peerDeviceId: String,
        host: String,
        port: Int,
        label: String,
        clientLane: TransportMethod,
        p2pLane: TransportMethod,
        batteryImpact: Int = 3
    ) {
        upsert(
            LinkCandidate(
                id = apId(peerDeviceId),
                kind = LinkKind.AP,
                available = true,
                label = label,
                peerHost = host,
                peerPort = port,
                peerDeviceId = peerDeviceId,
                batteryImpact = batteryImpact,
                transport = clientLane,
                losesWifi = false
            )
        )
        upsert(
            LinkCandidate(
                id = p2pApId(peerDeviceId),
                kind = LinkKind.AP,
                available = true,
                label = label,
                peerHost = host,
                peerPort = port,
                peerDeviceId = peerDeviceId,
                batteryImpact = batteryImpact,
                transport = p2pLane,
                losesWifi = false
            )
        )
    }

    fun removeLanPeer(peerDeviceId: String) {
        remove(lanId(peerDeviceId))
        remove(p2pLanId(peerDeviceId))
    }

    fun removeApPeer(peerDeviceId: String) {
        remove(apId(peerDeviceId))
        remove(p2pApId(peerDeviceId))
    }

    fun recordSuccess(id: String, latencyMs: Long?) {
        links.computeIfPresent(id) { _, current ->
            selector.reportSuccess(current.peerDeviceId ?: HUB_GROUP, current.method)
            current.copy(
                available = true,
                latencyMs = latencyMs ?: current.latencyMs,
                successCount = current.successCount + 1,
                consecutiveFailures = 0,
                lastAttemptAt = System.currentTimeMillis(),
                nextProbeAt = 0L
            )
        }
    }

    fun recordFailure(id: String, nowMs: Long = System.currentTimeMillis()) {
        links.computeIfPresent(id) { _, current ->
            selector.reportFailure(current.peerDeviceId ?: HUB_GROUP, current.method)
            val failures = current.consecutiveFailures + 1
            val capMs = if (current.kind == LinkKind.HUB_WIFI || current.kind == LinkKind.HUB_CELLULAR) {
                HUB_BACKOFF_CAP_MS
            } else {
                BACKOFF_CAP_MS
            }
            val delayMs = min(capMs, BACKOFF_BASE_MS * 2.0.pow((failures - 1).coerceAtMost(5)).toLong())
            current.copy(
                failCount = current.failCount + 1,
                consecutiveFailures = failures,
                lastAttemptAt = nowMs,
                nextProbeAt = nowMs + delayMs,
                available = true
            )
        }
    }

    /**
     * Records traffic and the outcome for one direction. Called after every
     * remote hop so the UI can show `→` and `←` per link/transport.
     */
    fun recordOut(
        id: String,
        latencyMs: Long? = null,
        bytes: Long = 0L,
        items: Long = 0L,
        ok: Boolean = true,
        nowMs: Long = System.currentTimeMillis()
    ) = recordDirection(id, outbound = true, latencyMs, bytes, items, ok, nowMs)

    fun recordIn(
        id: String,
        latencyMs: Long? = null,
        bytes: Long = 0L,
        items: Long = 0L,
        ok: Boolean = true,
        nowMs: Long = System.currentTimeMillis()
    ) = recordDirection(id, outbound = false, latencyMs, bytes, items, ok, nowMs)

    private fun recordDirection(
        id: String,
        outbound: Boolean,
        latencyMs: Long?,
        bytes: Long,
        items: Long,
        ok: Boolean,
        nowMs: Long
    ) {
        links.computeIfPresent(id) { _, current ->
            val prev = if (outbound) current.outbound else current.inbound
            val next = if (ok) {
                prev.plusTraffic(bytes, items, latencyMs, nowMs)
            } else {
                prev.copy(lastFailAt = nowMs, failures = prev.failures + 1)
            }
            if (outbound) current.copy(outbound = next) else current.copy(inbound = next)
        }
    }

    fun all(): List<LinkCandidate> = links.values.sortedWith(ladderComparator())

    /**
     * The lanes one peer can use right now, already translated into the SDK's
     * facts. Nothing here decides anything; [TransportSelector] does.
     */
    private fun candidatesFor(
        deviceId: String,
        deviceLinks: List<LinkCandidate>,
        operation: SyncOperation,
        nowMs: Long
    ): List<TransportCandidate> = deviceLinks.map { link ->
        val method = link.method
        val blockers = buildList {
            if (!link.available) add("not_available")
            if (!policy.isEnabled(method)) add("disabled")
            if (link.nextProbeAt > nowMs) add("backoff")
            if (method == TransportMethod.WIFI_DIRECT || method == TransportMethod.BLUETOOTH) add("not_implemented")
            if (!allowed(operation, method, link.kind)) add("operation_blocked")
            // Remote P2P is forbidden on cellular: the relay would be the same
            // price as the hub with none of its durability.
            if (method == TransportMethod.P2P_REMOTE && usesCellular(link)) {
                add("remote_p2p_blocked_on_cellular")
            }
        }
        TransportCandidate(
            method = method,
            facts = TransportFacts(
                eligible = blockers.isEmpty(),
                blockers = blockers,
                usesWifi = usesWifi(link),
                usesCellular = usesCellular(link),
                losesWifi = link.losesWifi,
                interfaceName = link.interfaceName,
                rateBytesPerSec = link.throughputBytesPerSec,
                measuredAt = link.measuredAt,
                latencyMs = link.latencyMs,
                label = link.label.ifBlank { link.peerHost ?: method.id }
            ),
            consecutiveFailures = link.consecutiveFailures,
            lastAttemptAt = link.lastAttemptAt
        )
    }

    /** Decision for one peer (or [HUB_GROUP] for the hub lanes). */
    fun planFor(
        deviceId: String,
        operation: SyncOperation,
        nowMs: Long = System.currentTimeMillis()
    ): TransportPlan {
        val deviceLinks = links.values.filter { groupOf(it) == deviceId }
        val plan = selector.plan(deviceId, candidatesFor(deviceId, deviceLinks, operation, nowMs))
        if (plan.switchedNow) onSwitch?.invoke(plan)
        return plan
    }

    /** One plan per destination, for the diagnostics page. */
    fun plans(
        operation: SyncOperation = SyncOperation.JOTTER_TEXT,
        nowMs: Long = System.currentTimeMillis()
    ): List<TransportPlan> = links.values.map { groupOf(it) }.distinct()
        .map { planFor(it, operation, nowMs) }
        .sortedByDescending { plan -> plan.selected != null }

    /**
     * Enabled + eligible + past backoff, ordered for failover in one tick.
     *
     * The order inside a peer comes from the selector: its chosen lane first,
     * then the remaining eligible lanes by score. Links are still interleaved
     * across peers so a single pass keeps one attempt per device before
     * retrying another lane of the same device.
     */
    fun ranked(operation: SyncOperation, nowMs: Long = System.currentTimeMillis()): List<LinkCandidate> {
        val grouped = links.values.groupBy { groupOf(it) }
        val perGroup = grouped.map { (deviceId, deviceLinks) ->
            val plan = planFor(deviceId, operation, nowMs)
            orderForPlan(deviceLinks, plan)
        }
        val out = ArrayList<LinkCandidate>(links.size)
        var index = 0
        while (true) {
            var added = false
            for (group in perGroup) {
                if (index < group.size) {
                    out.add(group[index])
                    added = true
                }
            }
            if (!added) break
            index++
        }
        return out
    }

    /** Eligible lanes of [deviceId], best first, per the last decision. */
    fun rankedFor(
        deviceId: String,
        operation: SyncOperation,
        nowMs: Long = System.currentTimeMillis()
    ): List<LinkCandidate> {
        val deviceLinks = links.values.filter { groupOf(it) == deviceId }
        return orderForPlan(deviceLinks, planFor(deviceId, operation, nowMs))
    }

    /**
     * Orders the links of one peer: the selected lane first, then the rest in
     * plan order. Lanes the selector vetoed (disabled, backoff, restriction)
     * are dropped, so the orchestrator never trips on them.
     */
    private fun orderForPlan(deviceLinks: List<LinkCandidate>, plan: TransportPlan): List<LinkCandidate> {
        val usable = plan.candidates.filter { it.eligible && !it.inCooldown }.map { it.method }
        return deviceLinks
            .filter { it.available && it.method.id in usable }
            .sortedWith(
                compareBy<LinkCandidate> { usable.indexOf(it.method.id) }
                    .thenByDescending { it.throughputBytesPerSec }
                    .thenBy { it.latencyMs ?: Long.MAX_VALUE / 4 }
            )
    }

    /** Records that a lane was actually used, which restarts its dwell window. */
    fun reportAttempt(link: LinkCandidate) = selector.reportAttempt(groupOf(link), link.method)

    fun bestFor(operation: SyncOperation, nowMs: Long = System.currentTimeMillis()): LinkCandidate? =
        ranked(operation, nowMs).firstOrNull()

    fun preferredId(operation: SyncOperation): String? = bestFor(operation)?.id

    /** Decision of the lane a link belongs to, for status/history. */
    fun planOf(link: LinkCandidate, nowMs: Long = System.currentTimeMillis()): TransportPlan =
        planFor(groupOf(link), SyncOperation.JOTTER_TEXT, nowMs)

    fun selector(): TransportSelector = selector

    private fun groupOf(link: LinkCandidate): String = link.peerDeviceId ?: HUB_GROUP

    private fun usesWifi(link: LinkCandidate): Boolean = when (link.kind) {
        LinkKind.LAN, LinkKind.AP, LinkKind.HUB_WIFI, LinkKind.WIFI_DIRECT -> true
        LinkKind.HUB_CELLULAR, LinkKind.BLUETOOTH -> false
    }

    private fun usesCellular(link: LinkCandidate): Boolean = link.kind == LinkKind.HUB_CELLULAR

    private fun allowed(operation: SyncOperation, method: TransportMethod, kind: LinkKind): Boolean = when {
        // Heavy media never rides cellular; LAN/AP/local radios are fine.
        kind == LinkKind.HUB_CELLULAR -> operation == SyncOperation.JOTTER_TEXT
        // Remote P2P is blocked by the facts, based on the interface it uses.
        else -> true
    }

    private fun ladderComparator(): Comparator<LinkCandidate> =
        compareBy<LinkCandidate> { it.tier }
            .thenByDescending { it.throughputBytesPerSec }
            .thenBy { it.latencyMs ?: Long.MAX_VALUE / 4 }
            .thenByDescending { it.stability }

    companion object {
        private const val BACKOFF_BASE_MS = 5_000L
        private const val BACKOFF_CAP_MS = 120_000L
        private const val HUB_BACKOFF_CAP_MS = 30_000L

        fun lanId(peerDeviceId: String) = "lan:$peerDeviceId"
        fun apId(peerDeviceId: String) = "ap:$peerDeviceId"
        fun p2pLanId(peerDeviceId: String) = "sync_p2p_lan:$peerDeviceId"
        fun p2pApId(peerDeviceId: String) = "sync_p2p_ap:$peerDeviceId"
        const val HUB_WIFI_ID = "hub_wifi"
        const val HUB_CELLULAR_ID = "hub_cellular"

        /** Pseudo device id for the hub lanes, which have no peer device. */
        const val HUB_GROUP = "hub"

        /** @deprecated Prefer [HUB_WIFI_ID] / [HUB_CELLULAR_ID]. Kept for callers mid-migration. */
        const val HUB_ID = HUB_WIFI_ID
    }
}
