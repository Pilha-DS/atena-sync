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

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.slf4j.LoggerFactory

/**
 * Applies local app sync to the relay replica, then converges with the best
 * remote link (LAN → hub Wi‑Fi → hub cellular), respecting transport toggles.
 */
class SyncOrchestrator(
    private val database: Database,
    private val syncService: SyncService,
    private val agendaSyncService: AgendaSyncService,
    private val agendaTimersSyncService: AgendaTimersSyncService,
    private val connections: ConnectionManager,
    private val peers: PeerRegistry,
    private val remote: RemoteSyncClient,
    private val deviceName: String,
    private val scope: CoroutineScope,
    private val activity: SyncActivity = SyncActivity(),
    private val networkKind: () -> NetworkKind = { NetworkDetector.current() },
    private val lanPresence: LanPresence? = null,
    private val lanPort: Int = DEFAULT_LAN_PORT,
    private val localHost: () -> String? = { null },
    private val apPeers: ApPeerProbe? = null,
    /** Universal streams: replicated peer-to-peer on LAN and AP. */
    private val appReplication: AppReplication? = null,
    /**
     * Universal streams over the hub. Only runs when the peer pass moved
     * nothing, so the LAN keeps the fast cadence and the server only sees what
     * the local network could not deliver.
     */
    private val hubAppReplication: AppReplication? = null,
    /** Minimum spacing between hub rounds; the peer cadence is the LAN one. */
    private val hubAppIntervalMs: Long = HUB_APP_INTERVAL_MS,
    /** Metered-network guard; null keeps the old unthrottled behaviour. */
    private val gate: SyncGate? = null,
    /** Heavy outbox drained when an unmetered lane wins. */
    private val heavyQueue: HeavyTransferQueue? = null,
    /** Keeps the old hub bridge for the legacy streams; the new path ignores it. */
    private val legacyHub: Boolean = true
) {
    fun activity(): SyncActivity = activity
    private val log = LoggerFactory.getLogger(SyncOrchestrator::class.java)
    private val mutex = Mutex()
    private var loopJob: Job? = null
    /**
     * Local app writes wake one replication round right away. Conflated so a
     * burst of writes (typing, scratchpad autosave) collapses into one round.
     */
    private val streamWake = Channel<Unit>(Channel.CONFLATED)
    private var streamWakeJob: Job? = null
    private val auditJson = Json { encodeDefaults = true; explicitNulls = false }

    /** Last hub round of the universal streams, to space the internet calls. */
    @Volatile
    private var lastHubAppRoundAt = 0L

    /**
     * Approximate wire size of a payload, used for the direction audit. Text
     * streams are small; a future blob transport must measure bytes in the
     * client instead of re-serialising here.
     */
    private inline fun <reified T> wireBytes(value: T): Long =
        runCatching { auditJson.encodeToString(value).toByteArray(Charsets.UTF_8).size.toLong() }.getOrDefault(0L)

    fun start() {
        refreshHubLink()
        loopJob = scope.launch(Dispatchers.IO) {
            while (isActive) {
                runCatching { lanPresence?.refresh() }
                    .onFailure { log.debug("lan presence refresh failed: {}", it.message) }
                runCatching { apPeers?.refresh() }
                    .onFailure { log.debug("AP peer refresh failed: {}", it.message) }
                runCatching { converge() }
                    .onFailure { log.debug("periodic converge failed: {}", it.message) }
                peers.prune(olderThanMs = 180_000L).forEach { peerId ->
                    connections.remove(ConnectionManager.lanId(peerId))
                }
                delay(LAN_PERIOD_MS)
            }
        }
        streamWakeJob = scope.launch(Dispatchers.IO) {
            for (ignored in streamWake) {
                runCatching { replicateStreams() }
                    .onFailure { log.debug("stream converge after local write failed: {}", it.message) }
            }
        }
    }

    fun stop() {
        loopJob?.cancel()
        loopJob = null
        streamWakeJob?.cancel()
        streamWakeJob = null
    }

    fun refreshHubLink() {
        val url = database.hubUrl()
        val token = database.hubToken()
        if (url.isNullOrBlank() || token.isNullOrBlank()) {
            connections.remove(ConnectionManager.HUB_WIFI_ID)
            connections.remove(ConnectionManager.HUB_CELLULAR_ID)
            return
        }

        // Upsert (not remove+add) so the direction audit and measured
        // throughput survive the periodic refresh.
        val network = networkKind()
        connections.upsert(
            LinkCandidate(
                id = ConnectionManager.HUB_WIFI_ID,
                kind = LinkKind.HUB_WIFI,
                available = network != NetworkKind.CELLULAR,
                label = url,
                batteryImpact = 15
            )
        )
        connections.upsert(
            LinkCandidate(
                id = ConnectionManager.HUB_CELLULAR_ID,
                kind = LinkKind.HUB_CELLULAR,
                available = network == NetworkKind.CELLULAR,
                label = url,
                batteryImpact = 40
            )
        )
    }

    suspend fun handleLocalSync(request: SyncRequest, fromPeer: Boolean = false): SyncResponse =
        mutex.withLock {
            if (fromPeer) {
                val response = syncService.sync(request)
                activity.recordApp(
                    SyncStreams.JOTTER,
                    request.deviceId,
                    request.deviceName.ifBlank { "peer" },
                    request.notes.size + request.deletions.size,
                    response.notes.size + response.deletions.size
                )
                return@withLock response
            }
            syncService.sync(request)
            runCatching { convergeLocked() }
                .onFailure { log.warn("converge after local sync: {}", it.message) }
            val response = syncService.sync(
                SyncRequest(
                    cursor = request.cursor,
                    deviceId = request.deviceId,
                    deviceName = request.deviceName
                )
            )
            activity.recordApp(
                SyncStreams.JOTTER,
                request.deviceId,
                request.deviceName,
                request.notes.size + request.deletions.size,
                response.notes.size + response.deletions.size
            )
            response
        }

    suspend fun handleAgendaSync(request: AgendaSyncRequest, fromPeer: Boolean = false): AgendaSyncResponse =
        mutex.withLock {
            if (fromPeer) {
                val response = agendaSyncService.sync(request)
                activity.recordApp(
                    SyncStreams.AGENDA,
                    request.deviceId,
                    request.deviceName.ifBlank { "peer" },
                    request.events.size + request.deletions.size,
                    response.events.size + response.deletions.size
                )
                return@withLock response
            }
            agendaSyncService.sync(request)
            runCatching { convergeLocked() }
                .onFailure { log.warn("converge after agenda sync: {}", it.message) }
            val response = agendaSyncService.sync(
                AgendaSyncRequest(
                    cursor = request.cursor,
                    deviceId = request.deviceId,
                    deviceName = request.deviceName
                )
            )
            activity.recordApp(
                SyncStreams.AGENDA,
                request.deviceId,
                request.deviceName,
                request.events.size + request.deletions.size,
                response.events.size + response.deletions.size
            )
            response
        }

    suspend fun handleAgendaTimersSync(
        request: AgendaTimerSyncRequest,
        fromPeer: Boolean = false
    ): AgendaTimerSyncResponse = mutex.withLock {
        if (fromPeer) {
            val response = agendaTimersSyncService.sync(request)
            activity.recordApp(
                SyncStreams.AGENDA_TIMERS,
                request.deviceId,
                request.deviceName.ifBlank { "peer" },
                request.timers.size + request.deletions.size,
                response.timers.size + response.deletions.size
            )
            return@withLock response
        }
        agendaTimersSyncService.sync(request)
        runCatching { convergeLocked() }
            .onFailure { log.warn("converge after agenda-timers sync: {}", it.message) }
        val response = agendaTimersSyncService.sync(
            AgendaTimerSyncRequest(
                cursor = request.cursor,
                deviceId = request.deviceId,
                deviceName = request.deviceName
            )
        )
        activity.recordApp(
            SyncStreams.AGENDA_TIMERS,
            request.deviceId,
            request.deviceName,
            request.timers.size + request.deletions.size,
            response.timers.size + response.deletions.size
        )
        response
    }

    suspend fun converge() = mutex.withLock { convergeLocked() }

    /**
     * Universal streams: a local app write wakes one immediate replication
     * round. Without it the snapshot only leaves on the periodic tick
     * ([LAN_PERIOD_MS]), so a manual sync in the app looks like it did nothing
     * until the daemon's own time comes around.
     */
    fun requestStreamConverge() {
        streamWake.trySend(Unit)
    }

    /**
     * Explicit "sync now" from an app on this machine: one streams round right
     * away, hub pass included, instead of waiting for the daemon's own tick.
     * Returns the streams the peer pass moved.
     */
    suspend fun convergeStreamsNow(): Int =
        mutex.withLock { convergeStreamsLocked(forceHub = true) }

    /** Local app write: peer pass now, hub pass when its spacing allows. */
    private suspend fun replicateStreams() {
        mutex.withLock { convergeStreamsLocked(forceHub = false) }
    }

    private suspend fun convergeLocked() {
        refreshHubLink()
        // Universal streams have their own loop and their own transports.
        convergeStreamsLocked(forceHub = false)
        // Heavy content only leaves on an unmetered route; the row stays in
        // the outbox otherwise and the next round tries again.
        runCatching { heavyQueue?.drain() }
            .onFailure { log.debug("heavy outbox drain failed: {}", it.message) }
        var attempts = 0
        for (link in connections.ranked(SyncOperation.JOTTER_TEXT)) {
            if (attempts++ >= MAX_ATTEMPTS_PER_TICK) break
            // Hub over cellular: one round per interval, only with pending data.
            if (link.kind == LinkKind.HUB_CELLULAR && gate?.canRunHub() == false) continue
            if (link.kind == LinkKind.HUB_CELLULAR) gate?.markHubRound()
            connections.reportAttempt(link)
            val ok = when (link.kind) {
                LinkKind.LAN, LinkKind.AP -> syncAllStreamsWithLocal(link)
                LinkKind.HUB_WIFI, LinkKind.HUB_CELLULAR -> if (legacyHub) syncAllStreamsWithHub(link) else false
                LinkKind.WIFI_DIRECT, LinkKind.BLUETOOTH -> false
            }
            if (ok) return
        }
    }

    /**
     * Universal streams: peer pass first, then the hub for what the local
     * lanes could not deliver.
     *
     * The hub round runs when the peer pass changed nothing (otherwise the
     * peer already has the snapshot), the hub is configured, and — unless the
     * caller forces it — enough time has passed since the last round. The hub
     * is one account-wide replica: the same convergence — LWW by `updatedAt`,
     * tie-break by `originDeviceId` — applies, so a device that comes home
     * merges with the LAN winner instead of raising a second clock.
     *
     * @return streams changed by the peer pass.
     */
    private suspend fun convergeStreamsLocked(forceHub: Boolean): Int {
        val peerChanged = runCatching { appReplication?.converge() }
            .onFailure { log.debug("app replication failed: {}", it.message) }
            .getOrNull() ?: 0
        val replication = hubAppReplication ?: return peerChanged
        if (peerChanged > 0) return peerChanged
        // A forced round still respects the metered guard: the user asked for
        // a sync, not for a transfer on their mobile data.
        if (gate?.canRunHub() == false) return peerChanged
        val now = System.currentTimeMillis()
        if (!forceHub && now - lastHubAppRoundAt < hubAppIntervalMs) return peerChanged
        lastHubAppRoundAt = now
        gate?.markHubRound()
        runCatching { replication.converge() }
            .onFailure { log.debug("hub app replication failed: {}", it.message) }
        return peerChanged
    }

    private suspend fun syncAllStreamsWithLocal(link: LinkCandidate): Boolean {
        val via = link.kind.name.lowercase()
        val peerId = link.peerDeviceId
        if (peerId == null) {
            connections.recordFailure(link.id)
            return false
        }
        val peer = peers.get(peerId)
        if (peer == null) {
            connections.recordFailure(link.id)
            return false
        }
        // Probe both directions: outbound proves we reach the peer; the
        // callback proves the peer reaches us (asymmetric firewalls).
        val token = database.authToken()
        val selfHost = localHostFor(peer.host)
        val probe = remote.probe(
            baseUrl = peer.baseUrl(),
            token = token,
            fromHost = selfHost,
            fromPort = lanPort
        )
        if (!probe.reachableOut) {
            connections.recordFailure(link.id)
            connections.recordOut(link.id, ok = false)
            log.debug("{} probe failed for {} at {}", via, peer.deviceName, peer.baseUrl())
            return false
        }
        connections.recordOut(link.id, probe.latencyOutMs, 0, 0)
        // Without our own LAN address, or on a peer that predates the probe
        // route, inbound is "not measured" rather than "failed".
        if (selfHost.isNotBlank() && !probe.legacyPeer) {
            connections.recordIn(
                link.id,
                latencyMs = probe.latencyInMs.takeIf { it > 0 },
                ok = probe.reachableIn
            )
            if (!probe.reachableIn) {
                log.debug("peer {} cannot reach us back (inbound blocked)", peer.deviceName)
            }
        }
        var ok = hopStream(SyncStreams.JOTTER, via, peer.deviceName) { syncJotterLan(link, peer) }
        ok = hopStream(SyncStreams.AGENDA, via, peer.deviceName) { syncAgendaLan(link, peer) } && ok
        hopStream(SyncStreams.AGENDA_TIMERS, via, peer.deviceName, warnOnFailure = false) {
            syncAgendaTimersLan(link, peer)
        }
        if (ok) {
            // AP endpoints are re-discovered by ApPeerProbe; storing them as
            // LAN would create a duplicate lane for the same address.
            if (link.kind == LinkKind.LAN) {
                lanPresence?.remember(peer.deviceId, peer.host, peer.port, peer.deviceName)
            }
        } else {
            connections.recordFailure(link.id)
        }
        return ok
    }

    /**
     * Runs one legacy stream against one lane and records the outcome for that
     * stream only: a broken agenda must never be reported as a Jotter error.
     * [warnOnFailure] is off where an old peer simply may not serve the stream.
     */
    private suspend fun hopStream(
        stream: String,
        via: String,
        target: String,
        warnOnFailure: Boolean = true,
        block: suspend () -> Unit
    ): Boolean = try {
        block()
        activity.recordRemote(stream, via, target, ok = true)
        true
    } catch (error: Exception) {
        activity.recordRemote(stream, via, target, ok = false, error = error.message)
        if (warnOnFailure) {
            log.warn("{} sync of {} with {} failed: {}", via, stream, target, error.message)
        } else {
            log.debug("{} sync of {} with {} skipped: {}", via, stream, target, error.message)
        }
        false
    }

    /**
     * Local address to advertise to this peer. On a private AP link the
     * reachable address is the one on the AP subnet (10.42.0.x), not the
     * router-facing Wi‑Fi address.
     */
    private fun localHostFor(peerHost: String): String {
        if (!peerHost.startsWith("${ApManager.DEFAULT_SUBNET}.")) {
            return localHost().orEmpty()
        }
        val prefix = peerHost.substringBeforeLast('.') + "."
        val onAp = runCatching {
            java.net.NetworkInterface.getNetworkInterfaces()?.toList()
                ?.asSequence()
                ?.filter { it.isUp && !it.isLoopback }
                ?.flatMap { it.inetAddresses.toList().asSequence() }
                ?.filterIsInstance<java.net.Inet4Address>()
                ?.firstOrNull { it.hostAddress?.startsWith(prefix) == true }
                ?.hostAddress
        }.getOrNull()
        return onAp ?: localHost().orEmpty()
    }

    private suspend fun syncJotterLan(link: LinkCandidate, peer: DiscoveredPeer) {
        val peerId = peer.deviceId
        val pullCursor = database.peerPullCursor(peerId, SyncStreams.JOTTER)
        val pushCursor = database.peerPushCursor(peerId, SyncStreams.JOTTER)
        val pushUpTo = syncService.currentSeq()
        val changes = syncService.changesSince(pushCursor)
        val outgoing = SyncRequest(
            cursor = pullCursor,
            deviceId = database.deviceId(),
            deviceName = deviceName,
            notes = changes.notes,
            deletions = changes.deletions,
            categories = changes.categories
        )
        val (response, latencyMs) = remote.sync(
            baseUrl = peer.baseUrl(),
            token = database.authToken(),
            request = outgoing,
            timeoutMs = RemoteSyncClient.TIMEOUT_LAN_MS
        )
        database.setPeerCursors(peerId, pullCursor = response.cursor, pushCursor = pushUpTo, stream = SyncStreams.JOTTER)
        applyJotterPull(response)
        peers.touchLatency(peerId, latencyMs)
        connections.recordSuccess(link.id, latencyMs)
        connections.recordOut(
            link.id,
            latencyMs = latencyMs,
            bytes = wireBytes(outgoing),
            items = (outgoing.notes.size + outgoing.deletions.size).toLong()
        )
        connections.recordIn(
            link.id,
            latencyMs = latencyMs,
            bytes = wireBytes(response),
            items = (response.notes.size + response.deletions.size).toLong()
        )
    }

    private suspend fun syncAgendaLan(link: LinkCandidate, peer: DiscoveredPeer) {
        val peerId = peer.deviceId
        val pullCursor = database.peerPullCursor(peerId, SyncStreams.AGENDA)
        val pushCursor = database.peerPushCursor(peerId, SyncStreams.AGENDA)
        val pushUpTo = agendaSyncService.currentSeq()
        val changes = agendaSyncService.changesSince(pushCursor)
        val outgoing = AgendaSyncRequest(
            cursor = pullCursor,
            deviceId = database.deviceId(),
            deviceName = deviceName,
            events = changes.events,
            deletions = changes.deletions
        )
        val (response, latencyMs) = remote.syncAgenda(
            baseUrl = peer.baseUrl(),
            token = database.authToken(),
            request = outgoing,
            timeoutMs = RemoteSyncClient.TIMEOUT_LAN_MS
        )
        database.setPeerCursors(peerId, pullCursor = response.cursor, pushCursor = pushUpTo, stream = SyncStreams.AGENDA)
        applyAgendaPull(response)
        connections.recordSuccess(link.id, latencyMs)
        connections.recordOut(
            link.id,
            latencyMs = latencyMs,
            bytes = wireBytes(outgoing),
            items = (outgoing.events.size + outgoing.deletions.size).toLong()
        )
        connections.recordIn(
            link.id,
            latencyMs = latencyMs,
            bytes = wireBytes(response),
            items = (response.events.size + response.deletions.size).toLong()
        )
    }

    private suspend fun syncAgendaTimersLan(link: LinkCandidate, peer: DiscoveredPeer) {
        val peerId = peer.deviceId
        val pullCursor = database.peerPullCursor(peerId, SyncStreams.AGENDA_TIMERS)
        val pushCursor = database.peerPushCursor(peerId, SyncStreams.AGENDA_TIMERS)
        val pushUpTo = agendaTimersSyncService.currentSeq()
        val changes = agendaTimersSyncService.changesSince(pushCursor)
        val outgoing = AgendaTimerSyncRequest(
            cursor = pullCursor,
            deviceId = database.deviceId(),
            deviceName = deviceName,
            timers = changes.timers,
            deletions = changes.deletions
        )
        val (response, latencyMs) = remote.syncAgendaTimers(
            baseUrl = peer.baseUrl(),
            token = database.authToken(),
            request = outgoing,
            timeoutMs = RemoteSyncClient.TIMEOUT_LAN_MS
        )
        database.setPeerCursors(
            peerId,
            pullCursor = response.cursor,
            pushCursor = pushUpTo,
            stream = SyncStreams.AGENDA_TIMERS
        )
        applyAgendaTimersPull(response)
        connections.recordSuccess(link.id, latencyMs)
        connections.recordOut(
            link.id,
            latencyMs = latencyMs,
            bytes = wireBytes(outgoing),
            items = (outgoing.timers.size + outgoing.deletions.size).toLong()
        )
        connections.recordIn(
            link.id,
            latencyMs = latencyMs,
            bytes = wireBytes(response),
            items = (response.timers.size + response.deletions.size).toLong()
        )
    }

    private suspend fun syncAllStreamsWithHub(link: LinkCandidate): Boolean {
        val url = database.hubUrl()
        val token = database.hubToken()
        if (url.isNullOrBlank() || token.isNullOrBlank()) {
            connections.recordFailure(link.id)
            return false
        }
        val via = link.kind.name.lowercase()
        var ok = hopStream(SyncStreams.JOTTER, via, url) { syncJotterHub(link, url, token) }
        ok = hopStream(SyncStreams.AGENDA, via, url) { syncAgendaHub(link, url, token) } && ok
        // Older hubs may not expose agenda-timers yet — don't fail the whole hop,
        // but its own stream still says it failed.
        hopStream(SyncStreams.AGENDA_TIMERS, via, url, warnOnFailure = false) {
            syncAgendaTimersHub(link, url, token)
        }
        if (!ok) connections.recordFailure(link.id)
        return ok
    }

    private suspend fun syncJotterHub(link: LinkCandidate, url: String, token: String) {
        val pullCursor = database.hubPullCursor(SyncStreams.JOTTER)
        val pushCursor = database.hubPushCursor(SyncStreams.JOTTER)
        val pushUpTo = syncService.currentSeq()
        val changes = syncService.changesSince(pushCursor)
        val outgoing = SyncRequest(
            cursor = pullCursor,
            deviceId = database.deviceId(),
            deviceName = deviceName,
            notes = changes.notes,
            deletions = changes.deletions,
            categories = changes.categories
        )
        val (response, latencyMs) = remote.sync(url, token, outgoing, timeoutMs = RemoteSyncClient.TIMEOUT_HUB_MS)
        database.setHubPullCursor(SyncStreams.JOTTER, response.cursor)
        database.setHubPushCursor(SyncStreams.JOTTER, pushUpTo)
        applyJotterPull(response)
        connections.recordSuccess(link.id, latencyMs)
        connections.recordOut(
            link.id,
            latencyMs = latencyMs,
            bytes = wireBytes(outgoing),
            items = (outgoing.notes.size + outgoing.deletions.size).toLong()
        )
        connections.recordIn(
            link.id,
            latencyMs = latencyMs,
            bytes = wireBytes(response),
            items = (response.notes.size + response.deletions.size).toLong()
        )
    }

    private suspend fun syncAgendaHub(link: LinkCandidate, url: String, token: String) {
        val pullCursor = database.hubPullCursor(SyncStreams.AGENDA)
        val pushCursor = database.hubPushCursor(SyncStreams.AGENDA)
        val pushUpTo = agendaSyncService.currentSeq()
        val changes = agendaSyncService.changesSince(pushCursor)
        val outgoing = AgendaSyncRequest(
            cursor = pullCursor,
            deviceId = database.deviceId(),
            deviceName = deviceName,
            events = changes.events,
            deletions = changes.deletions
        )
        val (response, latencyMs) = remote.syncAgenda(
            url, token, outgoing, timeoutMs = RemoteSyncClient.TIMEOUT_HUB_MS
        )
        database.setHubPullCursor(SyncStreams.AGENDA, response.cursor)
        database.setHubPushCursor(SyncStreams.AGENDA, pushUpTo)
        applyAgendaPull(response)
        connections.recordSuccess(link.id, latencyMs)
        connections.recordOut(
            link.id,
            latencyMs = latencyMs,
            bytes = wireBytes(outgoing),
            items = (outgoing.events.size + outgoing.deletions.size).toLong()
        )
        connections.recordIn(
            link.id,
            latencyMs = latencyMs,
            bytes = wireBytes(response),
            items = (response.events.size + response.deletions.size).toLong()
        )
    }

    private suspend fun syncAgendaTimersHub(link: LinkCandidate, url: String, token: String) {
        val pullCursor = database.hubPullCursor(SyncStreams.AGENDA_TIMERS)
        val pushCursor = database.hubPushCursor(SyncStreams.AGENDA_TIMERS)
        val pushUpTo = agendaTimersSyncService.currentSeq()
        val changes = agendaTimersSyncService.changesSince(pushCursor)
        val outgoing = AgendaTimerSyncRequest(
            cursor = pullCursor,
            deviceId = database.deviceId(),
            deviceName = deviceName,
            timers = changes.timers,
            deletions = changes.deletions
        )
        val (response, latencyMs) = remote.syncAgendaTimers(
            url, token, outgoing, timeoutMs = RemoteSyncClient.TIMEOUT_HUB_MS
        )
        database.setHubPullCursor(SyncStreams.AGENDA_TIMERS, response.cursor)
        database.setHubPushCursor(SyncStreams.AGENDA_TIMERS, pushUpTo)
        applyAgendaTimersPull(response)
        connections.recordSuccess(link.id, latencyMs)
        connections.recordOut(
            link.id,
            latencyMs = latencyMs,
            bytes = wireBytes(outgoing),
            items = (outgoing.timers.size + outgoing.deletions.size).toLong()
        )
        connections.recordIn(
            link.id,
            latencyMs = latencyMs,
            bytes = wireBytes(response),
            items = (response.timers.size + response.deletions.size).toLong()
        )
    }

    private fun applyJotterPull(response: SyncResponse) {
        if (response.notes.isEmpty() && response.deletions.isEmpty() && response.categories.isEmpty()) {
            return
        }
        syncService.sync(
            SyncRequest(
                cursor = syncService.currentSeq(),
                deviceId = database.deviceId(),
                deviceName = deviceName,
                notes = response.notes,
                deletions = response.deletions,
                categories = response.categories
            )
        )
    }

    private fun applyAgendaPull(response: AgendaSyncResponse) {
        if (response.events.isEmpty() && response.deletions.isEmpty()) return
        agendaSyncService.sync(
            AgendaSyncRequest(
                cursor = agendaSyncService.currentSeq(),
                deviceId = database.deviceId(),
                deviceName = deviceName,
                events = response.events,
                deletions = response.deletions
            )
        )
    }

    private fun applyAgendaTimersPull(response: AgendaTimerSyncResponse) {
        if (response.timers.isEmpty() && response.deletions.isEmpty()) return
        agendaTimersSyncService.sync(
            AgendaTimerSyncRequest(
                cursor = agendaTimersSyncService.currentSeq(),
                deviceId = database.deviceId(),
                deviceName = deviceName,
                timers = response.timers,
                deletions = response.deletions
            )
        )
    }

    companion object {
        const val LAN_PERIOD_MS = 10_000L
        const val MAX_ATTEMPTS_PER_TICK = 3
        /** Hub rounds of the universal streams are spaced to spare the server. */
        const val HUB_APP_INTERVAL_MS = 60_000L
    }
}
