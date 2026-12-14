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

import com.openappslabs.atena.sdk.model.AppStreamDto
import com.openappslabs.atena.sdk.network.NetworkDecision
import com.openappslabs.atena.sdk.network.NetworkGate
import com.openappslabs.atena.sdk.network.NetworkPolicy
import com.openappslabs.atena.sdk.selection.NetworkFacts
import com.openappslabs.atena.sdk.selection.NetworkFactsProvider
import com.openappslabs.atena.sdk.selection.TransportWeights
import kotlinx.serialization.json.Json
import org.slf4j.LoggerFactory

/**
 * The metered-network guard.
 *
 * Two rules live here, both expressed as "may this round run now?":
 *
 * 1. The hub over cellular is throttled to one round per
 *    `cellularMinIntervalMs` (20 s by default) and only runs when there is
 *    something pending, so a chatty app cannot turn mobile data into a
 *    continuous stream of tiny requests.
 * 2. Heavy content (large blobs, clipboard images) never leaves over a
 *    metered/cellular route. Local P2P lanes are unaffected: a phone on mobile
 *    data can still sync to the PC on the same Wi‑Fi, because that traffic
 *    never touches the cellular interface.
 */
class SyncGate(
    private val network: NetworkFactsProvider = NetworkFactsProvider { NetworkFacts.UNKNOWN },
    private val weights: () -> TransportWeights = { TransportWeights() },
    private val clock: () -> Long = System::currentTimeMillis,
    /** Shared SDK policy: Wi-Fi/LAN only unless mobile/metered is opted in. */
    private val policy: () -> NetworkPolicy = { NetworkPolicy.WIFI_ONLY }
) {

    private val gate = NetworkGate(policy = policy, facts = network)

    @Volatile
    private var lastHubRoundAt = 0L

    fun facts(): NetworkFacts = network.current()

    fun policy(): NetworkPolicy = gate.currentPolicy()

    fun check(): NetworkDecision = gate.check()

    /** Mobile/unknown/metered routes are blocked by the shared SDK policy. */
    fun allowedByPolicy(): Boolean = gate.allowed()

    /** A heavy transfer may leave only when the route costs the user nothing. */
    fun heavyAllowed(): Boolean {
        val decision = check()
        return decision.allowed && facts().allowsHeavy
    }

    fun hubIntervalMs(): Long = weights().stability.cellularMinIntervalMs

    fun canRunHub(nowMs: Long = clock()): Boolean {
        if (!check().allowed) return false
        val facts = facts()
        if (!facts.isCellularOnly) return true
        // Cellular only reaches here when the policy explicitly opted in.
        return nowMs - lastHubRoundAt >= hubIntervalMs()
    }

    fun markHubRound(nowMs: Long = clock()) {
        lastHubRoundAt = nowMs
    }
}

/**
 * Persistent outbox for heavy content blocked by the metered rule.
 *
 * `opId` is derived from the content (target + app + stream + clock) so the
 * same snapshot enqueued twice collapses into one row, and peers can dedupe
 * by the same id when it finally leaves.
 */
class HeavyTransferQueue(
    private val database: Database,
    private val gate: SyncGate,
    private val remote: RemoteSyncClient,
    private val token: () -> String,
    private val peers: PeerRegistry,
    /** Anything at or above this is "heavy". 256 KiB. */
    private val heavyThresholdBytes: Long = 256L * 1024L
) {
    private val log = LoggerFactory.getLogger(HeavyTransferQueue::class.java)
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    fun isHeavy(appId: String, sizeBytes: Long): Boolean =
        sizeBytes >= heavyThresholdBytes || appId.startsWith(CLIPBOARD_APP)

    /**
     * Stores [snapshot] for [target] and returns the `opId`. A row already
     * present is kept as is: the clock and payload are content-addressed.
     */
    fun enqueue(snapshot: AppStreamDto, target: String, reason: String): String {
        val payload = runCatching {
            json.encodeToString(AppStreamDto.serializer(), snapshot)
        }.getOrElse { return "" }
        val size = payload.length.toLong()
        val opId = opId(snapshot, target)
        database.enqueueTransfer(
            PendingTransferRow(
                opId = opId,
                target = target,
                appId = snapshot.appId,
                atenaId = snapshot.atenaId,
                contract = snapshot.contract,
                payload = payload,
                updatedAt = snapshot.updatedAt,
                originDeviceId = snapshot.originDeviceId,
                sizeBytes = size,
                kind = if (snapshot.data != null) "snapshot" else "blob",
                reason = reason,
                createdAt = System.currentTimeMillis()
            )
        )
        return opId
    }

    fun pending(limit: Int = 50): List<PendingTransferRow> = database.pendingTransfers(limit)

    fun count(): Int = database.pendingTransferCount()

    /**
     * Sends what can leave now. Only runs on an unmetered route; a failed hop
     * bumps the attempt counter and leaves the row for the next round.
     */
    suspend fun drain(limit: Int = 20): Int {
        if (!gate.heavyAllowed()) return 0
        var sent = 0
        for (row in database.pendingTransfers(limit)) {
            val peer = peers.get(row.target) ?: continue
            val snapshot = runCatching {
                json.decodeFromString(AppStreamDto.serializer(), row.payload)
            }.getOrNull() ?: run {
                database.dropTransfer(row.opId)
                continue
            }
            val ok = runCatching { remote.pushAppStream(peer.baseUrl(), token(), snapshot) }
                .getOrDefault(false)
            if (ok) {
                database.dropTransfer(row.opId)
                sent++
            } else {
                database.bumpTransfer(row.opId)
                log.debug("heavy transfer {} to {} still pending", row.opId, row.target)
            }
        }
        return sent
    }

    private fun opId(snapshot: AppStreamDto, target: String): String =
        "$target:${snapshot.appId}/${snapshot.atenaId}@${snapshot.updatedAt}"

    private companion object {
        /** Clipboard streams are heavy by nature (images, files). */
        const val CLIPBOARD_APP = "com.openappslabs.clipboard"
    }
}
