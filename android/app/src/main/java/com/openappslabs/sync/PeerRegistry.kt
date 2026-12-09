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

import com.openappslabs.atena.sdk.discovery.PeerSource
import java.util.concurrent.ConcurrentHashMap

/**
 * The peer type and the in-memory registry are the SDK's, so the SDK
 * replication loop can consume the daemon's discovery without an adapter.
 */
typealias DiscoveredPeer = com.openappslabs.atena.sdk.discovery.DiscoveredPeer
typealias PeerListener = com.openappslabs.atena.sdk.discovery.PeerListener
/** Where the replication loop reads peers from (LAN discovery or the hub). */
typealias PeerSource = com.openappslabs.atena.sdk.discovery.PeerSource

/** Presentation DTO still owned by the daemon's status API. */
fun DiscoveredPeer.toDto(paired: Boolean = false): PeerDto = PeerDto(
    deviceId = deviceId,
    deviceName = deviceName,
    host = host,
    port = port,
    lastSeenAt = lastSeenAt,
    latencyMs = latencyMs,
    paired = paired
)

class PeerRegistry : PeerSource {

    private val peers = ConcurrentHashMap<String, DiscoveredPeer>()

    /** Optional hook for bus events (device.connected / device.disconnected). */
    @Volatile
    var listener: PeerListener? = null

    fun upsert(peer: DiscoveredPeer) {
        val previous = peers.put(peer.deviceId, peer)
        if (previous == null) {
            listener?.onPeerConnected(peer)
        }
    }

    fun touchLatency(deviceId: String, latencyMs: Long) {
        peers.computeIfPresent(deviceId) { _, current ->
            current.copy(latencyMs = latencyMs, lastSeenAt = System.currentTimeMillis())
        }
    }

    fun remove(deviceId: String) {
        val removed = peers.remove(deviceId)
        if (removed != null) {
            listener?.onPeerDisconnected(removed)
        }
    }

    fun get(deviceId: String): DiscoveredPeer? = peers[deviceId]

    fun all(): List<DiscoveredPeer> = peers.values
        .sortedByDescending { it.lastSeenAt }
        .toList()

    override fun peers(): List<DiscoveredPeer> = all()

    /** Removes stale peers and returns their device ids so callers can drop orphan links. */
    fun prune(olderThanMs: Long = 60_000L): List<String> {
        val cutoff = System.currentTimeMillis() - olderThanMs
        val removed = mutableListOf<String>()
        peers.entries.removeIf { entry ->
            if (entry.value.lastSeenAt < cutoff) {
                removed.add(entry.key)
                listener?.onPeerDisconnected(entry.value)
                true
            } else {
                false
            }
        }
        return removed
    }
}
