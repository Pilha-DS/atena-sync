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

import java.net.URI

/**
 * The transport contract is the SDK's; the daemon only supplies the lanes it
 * knows about (normal LAN, its private access point and the hub). The legacy
 * [RemoteSyncClient] still carries the daemon's other streams, so it is reused
 * here instead of opening a second HTTP client.
 */
typealias AppTransport = com.openappslabs.atena.sdk.transport.AppTransport

open class RemoteSyncAppTransport(
    override val id: String,
    private val remote: RemoteSyncClient,
    private val token: () -> String,
    private val availability: (DiscoveredPeer) -> Boolean = { true },
    override val usesInternet: Boolean = id in setOf("remote", "hub", "p2p_remote")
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

/**
 * The hub lane for the universal streams: the daemon keeps the same replica on
 * the Atena Hub, so a device that is away from the LAN still converges.
 *
 * The hub speaks the same Protocol v1 as a peer, so only the address, the
 * account token and the (longer) timeout differ — the convergence algorithm is
 * untouched. The hub is one account-wide replica, not a device: it enters the
 * replication table as a synthetic peer so the selector and the activity
 * history treat it like any other lane.
 */
class HubAppTransport(
    private val remote: RemoteSyncClient,
    private val hubUrl: () -> String?,
    private val hubToken: () -> String?
) : AppTransport {

    override val id: String = PEER_ID
    override val usesInternet: Boolean get() = true

    override fun available(peer: DiscoveredPeer): Boolean =
        peer.deviceId == PEER_ID && target() != null

    override suspend fun list(peer: DiscoveredPeer): List<AppStreamSummaryDto>? =
        target()?.let { (url, token) ->
            remote.listAppStreams(
                baseUrl = url,
                token = token,
                path = RemoteSyncClient.PATH_HUB_APPS,
                timeoutMs = RemoteSyncClient.TIMEOUT_HUB_MS,
                // A hub that does not serve Protocol v1 must stay silent, not
                // look like an empty replica.
                emptyOnNotFound = false
            )
        }

    override suspend fun pull(
        peer: DiscoveredPeer,
        appId: String,
        atenaId: String
    ): AppStreamDto? = target()?.let { (url, token) ->
        remote.pullAppStream(
            baseUrl = url,
            token = token,
            appId = appId,
            atenaId = atenaId,
            path = RemoteSyncClient.PATH_HUB_APPS,
            timeoutMs = RemoteSyncClient.TIMEOUT_HUB_MS
        )
    }

    override suspend fun push(peer: DiscoveredPeer, snapshot: AppStreamDto): Boolean =
        target()?.let { (url, token) ->
            remote.pushAppStream(
                baseUrl = url,
                token = token,
                snapshot = snapshot,
                path = RemoteSyncClient.PATH_HUB_APPS,
                timeoutMs = RemoteSyncClient.TIMEOUT_HUB_MS
            )
        } ?: false

    /** Hub address and token, or `null` when the hub is not configured. */
    private fun target(): Pair<String, String>? {
        val url = hubUrl()?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val token = hubToken()?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return url to token
    }

    companion object {
        /** Also the transport id: the SDK maps it to `TransportMethod.HUB`. */
        const val PEER_ID = "hub"

        /**
         * Synthetic peer standing for the hub, or `null` when it is not
         * configured — which keeps the lane out of the replication table.
         */
        fun peer(hubUrl: String?): DiscoveredPeer? {
            val raw = hubUrl?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            val uri = runCatching { URI(raw) }.getOrNull() ?: return null
            val host = uri.host?.takeIf { it.isNotBlank() } ?: return null
            val port = when {
                uri.port > 0 -> uri.port
                uri.scheme?.equals("https", ignoreCase = true) == true -> 443
                else -> 80
            }
            return DiscoveredPeer(
                deviceId = PEER_ID,
                deviceName = "Atena Hub",
                host = host,
                port = port
            )
        }
    }
}

private fun isApPeer(peer: DiscoveredPeer): Boolean =
    peer.host.startsWith("${ApManager.DEFAULT_SUBNET}.")


/**
 * Late-bound transport lane: lets the universal stream replication include a
 * lane whose concrete transport is only created when its module activates
 * (for example the remote P2P lane, which depends on the hub client).
 */
class DynamicAppTransport(
    override val id: String,
    private val provider: () -> AppTransport?
) : AppTransport {
    override val usesInternet: Boolean get() = provider()?.usesInternet == true

    override fun available(peer: DiscoveredPeer): Boolean = provider()?.available(peer) == true

    override suspend fun list(peer: DiscoveredPeer): List<AppStreamSummaryDto>? =
        provider()?.list(peer)

    override suspend fun pull(peer: DiscoveredPeer, appId: String, atenaId: String): AppStreamDto? =
        provider()?.pull(peer, appId, atenaId)

    override suspend fun push(peer: DiscoveredPeer, snapshot: AppStreamDto): Boolean =
        provider()?.push(peer, snapshot) ?: false
}
