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
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.slf4j.LoggerFactory

/**
 * Runs the AP direction chosen in the private-network settings.
 *
 * - `host`: brings up the private AP for the first paired peer. The Linux
 *   [ApManager] already enables forwarding + NAT, so clients that join it use
 *   the PC as an internet bridge.
 * - `join`: joins the peer's AP. Credentials come from the peer's `/v1/ap`
 *   when it is reachable (needed for an Android-hosted hotspot, whose
 *   passphrase is system-generated), falling back to the derived pair
 *   credentials used by the PC-hosted AP.
 */
class ApAutoConnect(
    private val database: Database,
    private val policy: TransportPolicy,
    private val apManager: ApManager,
    private val peers: PeerRegistry,
    private val remote: RemoteSyncClient,
    private val scope: CoroutineScope,
    private val ownDeviceId: () -> String
) {
    private val log = LoggerFactory.getLogger(ApAutoConnect::class.java)
    private var job: Job? = null
    private val wakeSignal = Channel<Unit>(Channel.CONFLATED)

    @Volatile
    private var hostedByAuto = false

    private var lastHostAttemptAt = 0L
    private var lastHostAttemptSsid = ""
    private var lastJoinAttemptAt = 0L

    fun start() {
        if (job?.isActive == true) return
        job = scope.launch(Dispatchers.IO) {
            while (isActive) {
                runCatching { tick() }
                    .onFailure { log.debug("AP auto-connect tick failed: {}", it.message) }
                // Event-driven: network/config/peer changes wake the loop.
                // The slow reconciliation period is only a safety net.
                withTimeoutOrNull(RECONCILE_MS) { wakeSignal.receive() }
            }
        }
    }

    fun stop() {
        job?.cancel()
        job = null
    }

    /** Requests an immediate reconciliation (config, peer or network change). */
    fun wake() {
        wakeSignal.trySend(Unit)
    }

    private suspend fun tick() {
        if (!database.apAutoConnect()) {
            if (hostedByAuto) {
                runCatching { apManager.down() }
                hostedByAuto = false
            }
            return
        }
        when (policy.apEffectiveRole()) {
            ApAuto.ROLE_HOST -> tickHost()
            ApAuto.ROLE_JOIN -> tickJoin()
            else -> Unit
        }
    }

    private fun tickHost() {
        val peerId = primaryPeerId() ?: return
        val creds = ApIdentity.derive(database.authToken(), ownDeviceId(), peerId)
        val status = apManager.status()
        if (status.active && status.role == ApManager.ROLE_HOST) {
            hostedByAuto = true
            if (status.ssid == creds.ssid) return
        }
        val now = System.currentTimeMillis()
        if (creds.ssid == lastHostAttemptSsid && now - lastHostAttemptAt < HOST_RETRY_MS) return
        lastHostAttemptAt = now
        lastHostAttemptSsid = creds.ssid
        val result = apManager.up(creds)
        hostedByAuto = result.active && result.role == ApManager.ROLE_HOST
        if (result.active) {
            log.info("AP auto-host ativo: ssid={} canal={}", result.ssid, result.channel)
        } else if (result.reason.isNotBlank()) {
            log.debug("AP auto-host não subiu: {}", result.reason)
        }
    }

    private suspend fun tickJoin() {
        if (hostedByAuto && apManager.status().role == ApManager.ROLE_HOST) {
            apManager.down()
            hostedByAuto = false
        }
        val current = apManager.status()
        if (current.active && current.role == ApManager.ROLE_CLIENT) return
        if (current.active && current.role == ApManager.ROLE_HOST) return

        val now = System.currentTimeMillis()
        if (now - lastJoinAttemptAt < JOIN_RETRY_MS) return
        lastJoinAttemptAt = now

        val paired = pairedPeerIds()
        if (paired.isEmpty()) return
        for (peerId in paired) {
            val candidate = credentialsForPeer(peerId) ?: continue
            val result = apManager.join(candidate.ssid, candidate.psk)
            if (result.active && result.role == ApManager.ROLE_CLIENT) {
                log.info("AP auto-join conectado em {} gateway={}", candidate.ssid, result.host)
                return
            }
            log.debug("AP auto-join em {} falhou: {}", candidate.ssid, result.reason)
        }
    }

    /** Actual credentials from the peer when it hosts; derived creds otherwise. */
    private suspend fun credentialsForPeer(peerId: String): ApCredentials? {
        val peer = peers.get(peerId)
        if (peer != null) {
            val info = remote.apInfo(peer.baseUrl(), database.authToken(), ownDeviceId())
            if (info != null && info.active && info.role == ApManager.ROLE_HOST &&
                info.ssid.isNotBlank() && info.psk.isNotBlank()
            ) {
                return ApCredentials(info.ssid, info.psk, info.hidden)
            }
        }
        return ApIdentity.derive(database.authToken(), ownDeviceId(), peerId)
    }

    private fun primaryPeerId(): String? = pairedPeerIds().firstOrNull()

    private fun pairedPeerIds(): List<String> {
        val own = ownDeviceId()
        return database.pairedDeviceIds()
            .filter { it.isNotBlank() && it != own }
            .sorted()
    }

    private companion object {
        const val RECONCILE_MS = 15_000L
        const val HOST_RETRY_MS = 15_000L
        const val JOIN_RETRY_MS = 15_000L
    }
}
