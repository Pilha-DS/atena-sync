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

import com.openappslabs.atena.sdk.discovery.DiscoveredPeer
import com.openappslabs.atena.sdk.hub.HubRendezvousClient
import com.openappslabs.atena.sdk.model.PresenceRequest
import com.openappslabs.atena.sdk.model.RelayAppRequest
import com.openappslabs.atena.sdk.model.RelayAppResponse
import com.openappslabs.atena.sdk.selection.TransportMethod
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import org.slf4j.LoggerFactory

/**
 * The daemon's side of remote P2P.
 *
 * It publishes where this device can be reached (presence), keeps a
 * `p2p_remote` link for each remote peer it learns about, and serves the relay
 * inbox: a peer that cannot open a direct connection sends `appreq` frames and
 * this agent executes them against the local daemon, exactly as if the request
 * had arrived over the LAN.
 *
 * The agent never carries a payload it was not asked for: frames are opaque,
 * bounded by the hub (`MAX_FRAME_CHARS`) and by the stream limits here.
 */
class RemotePeerAgent(
    private val database: Database,
    private val peers: PeerRegistry,
    private val connections: ConnectionManager,
    private val remote: RemoteSyncClient,
    private val gate: SyncGate,
    private val scope: CoroutineScope,
    private val deviceName: String,
    private val identity: () -> AgentIdentity
) {
    data class AgentIdentity(
        val lanHost: String = "",
        val lanPort: Int = 0,
        val apRole: String = "none"
    )

    private val log = LoggerFactory.getLogger(RemotePeerAgent::class.java)
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    @Volatile
    private var job: Job? = null
    @Volatile
    private var client: HubRendezvousClient? = null

    private var lastSeq = 0L
    private var lastPresenceAt = 0L

    /**
     * Clipboard and notifications share this inbox: they are small frames that
     * a peer without a route to us sends through the hub.
     */
    @Volatile
    private var relay: RelayClipboard? = null

    /** Wired after construction: the relay pushes through the client owned here. */
    fun attachRelay(value: RelayClipboard) {
        relay = value
    }

    /** The hub client, for the paths that push frames outside the tick. */
    fun hubClient(): HubRendezvousClient? = client

    fun start() = reload()

    /** Rebuilds the hub client after the URL/token change. */
    fun reload() {
        job?.cancel()
        if (!hubConfigured()) {
            client?.close()
            client = null
            removeRemoteLinks()
            return
        }
        val url = database.hubUrl().orEmpty()
        val token = database.hubToken().orEmpty()
        client = HubRendezvousClient(baseUrl = url, token = { token })
        job = scope.launch(Dispatchers.IO) {
            while (isActive) {
                runCatching { tick() }.onFailure { log.debug("remote agent: {}", it.message) }
                delay(if (gate.facts().isCellularOnly) CELLULAR_PERIOD_MS else PERIOD_MS)
            }
        }
    }

    fun stop() {
        job?.cancel()
        job = null
        client?.close()
        client = null
    }

    /** Probe used by tests: one round of presence + inbox without waiting. */
    internal suspend fun tick() {
        val hub = client ?: return
        val facts = gate.facts()
        // Paid route, no traffic: the inbox poll alone would keep spending the
        // user's mobile data. The frames stay queued at the hub until Wi-Fi.
        if (facts.cellular || facts.metered) return
        // Presence is cheap but not free: refresh less often on mobile data.
        val presenceEvery = if (facts.isCellularOnly) PRESENCE_CELLULAR_MS else PRESENCE_MS
        val now = System.currentTimeMillis()
        if (now - lastPresenceAt >= presenceEvery) {
            lastPresenceAt = now
            hub.publishPresence(
                PresenceRequest(
                    deviceId = database.deviceId(),
                    deviceName = deviceName,
                    lanHost = identity().lanHost,
                    lanPort = identity().lanPort,
                    apRole = identity().apRole,
                    capabilities = listOf("app_streams"),
                    ttlSeconds = PRESENCE_TTL_SECONDS
                )
            )
            learnPeers(hub)
        }
        drainInbox(hub)
    }

    /** Peers published by the hub become `p2p_remote` candidates. */
    private suspend fun learnPeers(hub: HubRendezvousClient) {
        if (gate.facts().isCellularOnly) return // remote P2P is forbidden here
        val self = database.deviceId()
        val seen = mutableSetOf<String>()
        for (device in hub.presence()) {
            if (device.deviceId == self) continue
            // What the device reports about itself wins. `endpoint` is filled
            // by the hub when the device sends nothing, and then it names the
            // *hub*, not the peer — using it first would overwrite the peer's
            // real LAN address with the server's.
            val endpointHost = device.endpoint
                .removePrefix("http://").removePrefix("https://")
                .substringBefore('/').substringBefore(':')
                .takeIf { it.isNotBlank() }
            val endpointPort = device.endpoint.substringAfterLast(':', "")
                .toIntOrNull()?.takeIf { it > 0 }
            val host = device.lanHost.trim().ifBlank { endpointHost.orEmpty() }
            val port = device.lanPort.takeIf { it > 0 } ?: endpointPort ?: 0
            if (host.isBlank() || port !in 1..65535) continue
            seen += device.deviceId
            peers.upsert(
                DiscoveredPeer(
                    deviceId = device.deviceId,
                    deviceName = device.deviceName.ifBlank { device.deviceId.take(8) },
                    host = host,
                    port = port
                )
            )
            connections.upsert(
                LinkCandidate(
                    id = remoteId(device.deviceId),
                    kind = LinkKind.HUB_WIFI,
                    available = true,
                    latencyMs = null,
                    label = "${device.deviceName.ifBlank { device.deviceId.take(8) }} · remoto",
                    peerHost = host,
                    peerPort = port,
                    peerDeviceId = device.deviceId,
                    transport = TransportMethod.P2P_REMOTE,
                    interfaceName = gate.facts().interfaceName
                )
            )
        }
        // Peers that stopped publishing lose their remote lane.
        connections.all()
            .filter { it.transport == TransportMethod.P2P_REMOTE && it.peerDeviceId !in seen }
            .forEach { connections.remove(it.id) }
    }

    private suspend fun drainInbox(hub: HubRendezvousClient) {
        val self = database.deviceId()
        val inbox = "$self.relay"
        val frames = hub.frames(inbox, lastSeq)
        if (frames.isEmpty()) return
        val localBase = "http://127.0.0.1:${identity().lanPort}"
        val token = database.authToken()
        var through = lastSeq
        for (frame in frames) {
            through = maxOf(through, frame.seq)
            if (relay?.handle(frame) == true) continue
            if (frame.kind != "appreq") continue
            val request = runCatching {
                json.decodeFromString(RelayAppRequest.serializer(), frame.payload)
            }.getOrNull() ?: continue
            val response = execute(localBase, token, request)
            val payload = runCatching {
                json.encodeToString(RelayAppResponse.serializer(), response)
            }.getOrNull() ?: continue
            val replyTo = request.replyTo.ifBlank { "${frame.fromDeviceId}.sdk" }
            hub.pushFrame(
                toDeviceId = replyTo,
                fromDeviceId = self,
                kind = "appres",
                payload = payload,
                ttlSeconds = 120
            )
        }
        lastSeq = through
        hub.ack(inbox, through)
    }

    private suspend fun execute(base: String, token: String, request: RelayAppRequest): RelayAppResponse =
        runCatching {
            when (request.op) {
                "list" -> RelayAppResponse(
                    id = request.id,
                    ok = true,
                    list = remote.listAppStreams(base, token).orEmpty()
                )
                "pull" -> RelayAppResponse(
                    id = request.id,
                    ok = true,
                    snapshot = remote.pullAppStream(base, token, request.appId, request.atenaId)
                )
                "push" -> {
                    val snapshot = request.snapshot
                    if (snapshot == null) {
                        RelayAppResponse(id = request.id, ok = false, error = "snapshot is required")
                    } else {
                        RelayAppResponse(
                            id = request.id,
                            ok = true,
                            pushed = remote.pushAppStream(base, token, snapshot)
                        )
                    }
                }
                else -> RelayAppResponse(id = request.id, ok = false, error = "unknown op")
            }
        }.getOrElse {
            RelayAppResponse(id = request.id, ok = false, error = it.message.orEmpty())
        }

    private fun hubConfigured(): Boolean =
        !database.hubUrl().isNullOrBlank() && !database.hubToken().isNullOrBlank()

    private fun removeRemoteLinks() {
        connections.all()
            .filter { it.transport == TransportMethod.P2P_REMOTE }
            .forEach { connections.remove(it.id) }
    }

    private fun remoteId(deviceId: String) = "remote:$deviceId"

    private companion object {
        const val PERIOD_MS = 5_000L
        /** On mobile data the inbox is polled less often, and presence too. */
        const val CELLULAR_PERIOD_MS = 30_000L
        const val PRESENCE_MS = 60_000L
        const val PRESENCE_CELLULAR_MS = 180_000L
        const val PRESENCE_TTL_SECONDS = 180
    }
}
