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

import com.openappslabs.atena.sdk.selection.TransportMethod
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.timeout
import io.ktor.client.request.get
import io.ktor.serialization.kotlinx.json.json
import kotlinx.serialization.json.Json
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap

/**
 * Discovers peers reachable through the private AP, where mDNS does not cross
 * the host's NAT.
 *
 *  - Host side (PC running `ap up`): reads dnsmasq leases and probes each
 *    client on the LAN port.
 *  - Client side (phone joined to that AP): probes the default gateway.
 *
 * A hit creates an `ap:<deviceId>` link. LAN discovery keeps its own
 * `lan:<deviceId>` link, and the ladder picks the faster one at runtime using
 * the measured goodput from the audit.
 */
class ApPeerProbe(
    private val peers: PeerRegistry,
    private val connections: ConnectionManager,
    private val lanPort: Int,
    private val ownDeviceId: () -> String,
    private val gateway: () -> String? = { null },
    private val leaseFile: Path? = null,
    private val subnet: String = ApManager.DEFAULT_SUBNET,
    /** Our role in this AP: hosting it or joined to the peer's. */
    private val role: () -> String = { ApManager.ROLE_HOST },
    /** Lane when we host the AP (peer joined us). On Android we host as the phone. */
    private val hostedLane: TransportMethod = TransportMethod.CLIENT_AP_PHONE_HOST,
    /** Lane when we joined the peer's AP (the PC hosts it). */
    private val joinedLane: TransportMethod = TransportMethod.CLIENT_AP_PC_HOST,
    /** Sync P2P lane when we host the AP (Android hosts as the phone). */
    private val hostedP2pLane: TransportMethod = TransportMethod.SYNC_P2P_AP_PHONE_HOST,
    /** Sync P2P lane when we joined the peer's AP (the PC hosts it). */
    private val joinedP2pLane: TransportMethod = TransportMethod.SYNC_P2P_AP_PC_HOST
) {
    private val log = LoggerFactory.getLogger(ApPeerProbe::class.java)

    /** deviceId → last time a probe answered for it. */
    private val seen = ConcurrentHashMap<String, Long>()

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    private val http = HttpClient(CIO) {
        expectSuccess = false
        install(ContentNegotiation) { json(json) }
        install(HttpTimeout) {
            connectTimeoutMillis = 600
            requestTimeoutMillis = 1_500
            socketTimeoutMillis = 1_500
        }
    }

    fun close() {
        http.close()
    }

    suspend fun refresh() {
        // Leases live on the PC-hosted AP subnet; the gateway is valid for
        // either direction (including a phone-hosted AP with another subnet).
        val gateways = listOfNotNull(gateway()?.trim())
            .filter { it.isNotBlank() && it != "0.0.0.0" }
        val candidates = (leases().filter { it.startsWith("$subnet.") } + gateways)
            .distinct()
        if (candidates.isEmpty()) {
            expireStale()
            return
        }
        val now = System.currentTimeMillis()
        for (host in candidates) {
            val health = probe(host) ?: continue
            val deviceId = health.deviceId.trim()
            if (deviceId.isEmpty() || deviceId == ownDeviceId()) continue
            val name = health.deviceName.ifBlank { deviceId.take(8) }
            val peer = DiscoveredPeer(
                deviceId = deviceId,
                deviceName = name,
                host = host,
                port = lanPort
            )
            peers.upsert(peer)
            val joined = role() == ApManager.ROLE_CLIENT
            connections.upsertApPeer(
                peerDeviceId = deviceId,
                host = host,
                port = lanPort,
                label = "$name · AP",
                clientLane = if (joined) joinedLane else hostedLane,
                p2pLane = if (joined) joinedP2pLane else hostedP2pLane
            )
            seen[deviceId] = now
            log.info("AP peer alive: {} at {}:{}", name, host, lanPort)
        }
        expireStale(now)
    }

    /** Drops AP links whose peer stopped answering for [STALE_MS]. */
    private fun expireStale(now: Long = System.currentTimeMillis()) {
        val cutoff = now - STALE_MS
        seen.entries.removeIf { entry ->
            val stale = entry.value < cutoff
            if (stale) {
                connections.removeApPeer(entry.key)
                log.info("AP peer gone: {}", entry.key)
            }
            stale
        }
    }

    /** dnsmasq lease file lines: `<expiry> <mac> <ip> <hostname> <client-id>`. */
    private fun leases(): List<String> {
        val file = leaseFile ?: return emptyList()
        return runCatching {
            if (!Files.exists(file)) emptyList()
            else Files.readAllLines(file).mapNotNull { line ->
                line.split(' ').getOrNull(2)?.trim()?.takeIf { it.isNotEmpty() }
            }
        }.getOrDefault(emptyList())
    }

    private suspend fun probe(host: String): HealthResponse? = runCatching {
        val response = http.get("http://$host:$lanPort/health") {
            timeout {
                connectTimeoutMillis = 600
                requestTimeoutMillis = 1_500
            }
        }
        if (response.status.value !in 200..299) return null
        val health = response.body<HealthResponse>()
        if (health.name != "atena-sync" && health.name.isBlank()) return null
        health
    }.getOrElse {
        log.debug("AP probe {}:{} failed: {}", host, lanPort, it.message)
        null
    }

    private companion object {
        const val STALE_MS = 60_000L
    }
}
