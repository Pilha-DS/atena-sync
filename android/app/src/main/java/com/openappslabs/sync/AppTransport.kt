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

/**
 * The transport contract is the SDK's; the daemon only supplies the two lanes
 * it knows about (normal LAN and its private access point). The legacy
 * [RemoteSyncClient] still carries the daemon's other streams, so it is reused
 * here instead of opening a second HTTP client.
 */
typealias AppTransport = com.openappslabs.atena.sdk.transport.AppTransport

open class RemoteSyncAppTransport(
    override val id: String,
    private val remote: RemoteSyncClient,
    private val token: () -> String,
    private val availability: (DiscoveredPeer) -> Boolean = { true }
) : AppTransport {

    override fun available(peer: DiscoveredPeer): Boolean = availability(peer)

    override suspend fun list(peer: DiscoveredPeer): List<AppStreamSummaryDto>? =
        remote.listAppStreams(peer.baseUrl(), token())

    override suspend fun pull(peer: DiscoveredPeer, appId: String, atenaId: String): AppStreamDto? =
        remote.pullAppStream(peer.baseUrl(), token(), appId, atenaId)

    override suspend fun push(peer: DiscoveredPeer, snapshot: AppStreamDto): Boolean =
        remote.pushAppStream(peer.baseUrl(), token(), snapshot)
}

/** Peers reachable on the normal LAN/Wi‑Fi address. */
class LanAppTransport(
    remote: RemoteSyncClient,
    token: () -> String
) : RemoteSyncAppTransport("lan", remote, token) {
    override fun available(peer: DiscoveredPeer): Boolean = !isApPeer(peer)
}

/** Peers reachable through the daemon's private access point. */
class ApAppTransport(
    remote: RemoteSyncClient,
    token: () -> String
) : RemoteSyncAppTransport("ap", remote, token) {
    override fun available(peer: DiscoveredPeer): Boolean = isApPeer(peer)
}

private fun isApPeer(peer: DiscoveredPeer): Boolean =
    peer.host.startsWith("${ApManager.DEFAULT_SUBNET}.")
