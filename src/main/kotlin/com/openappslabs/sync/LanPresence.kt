/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Atena Sync
 */

package com.openappslabs.sync

import com.openappslabs.atena.sdk.discovery.httpBaseUrl
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.timeout
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.slf4j.LoggerFactory

/**
 * Keeps LAN endpoints for paired peers when mDNS is blocked: local store +
 * optional hub presence + short TCP probe. Soft-fails if the hub has no
 * presence API.
 */
class LanPresence(
    private val database: Database,
    private val peers: PeerRegistry,
    private val connections: ConnectionManager,
    private val deviceName: String,
    private val lanPort: Int,
    private val localHost: () -> String?
) {

    private val log = LoggerFactory.getLogger(LanPresence::class.java)

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private val http = HttpClient(CIO) {
        expectSuccess = false
        install(ContentNegotiation) { json(json) }
        install(HttpTimeout) {
            connectTimeoutMillis = 1_200
            requestTimeoutMillis = 3_000
            socketTimeoutMillis = 3_000
        }
    }

    fun close() {
        http.close()
    }

    fun remember(deviceId: String, host: String, port: Int, name: String = "") {
        val id = deviceId.trim()
        val h = host.trim()
        if (id.isEmpty() || h.isEmpty() || port <= 0) return
        if (id == database.deviceId()) return
        database.upsertLanEndpoint(id, h, port, name.ifBlank { id })
    }

    suspend fun refresh() = withContext(Dispatchers.IO) {
        val host = localHost()?.takeIf { it.isNotBlank() }
        if (host != null) {
            announceToHub(host)
            pullFromHub()
        }
        probeStoredEndpoints()
    }

    private suspend fun announceToHub(lanHost: String) {
        val hubUrl = database.hubUrl() ?: return
        val hubToken = database.hubToken() ?: return
        val body = PresenceDto(
            deviceId = database.deviceId(),
            deviceName = deviceName,
            lanHost = lanHost,
            lanPort = lanPort,
            at = System.currentTimeMillis()
        )
        runCatching {
            val response = http.put("${hubUrl.trimEnd('/')}/api/v1/presence") {
                timeout { requestTimeoutMillis = 5_000 }
                header(HttpHeaders.Authorization, "Bearer $hubToken")
                header(HttpHeaders.UserAgent, "AtenaSync/0.1")
                contentType(ContentType.Application.Json)
                setBody(body)
            }
            if (response.status.value in 200..299) {
                log.debug("hub presence announced")
            } else {
                log.debug("hub presence announce skipped: HTTP {}", response.status.value)
            }
        }.onFailure { log.debug("hub presence announce failed: {}", it.message) }
    }

    private suspend fun pullFromHub() {
        val hubUrl = database.hubUrl() ?: return
        val hubToken = database.hubToken() ?: return
        val list = runCatching {
            val response = http.get("${hubUrl.trimEnd('/')}/api/v1/presence") {
                timeout { requestTimeoutMillis = 5_000 }
                header(HttpHeaders.Authorization, "Bearer $hubToken")
                header(HttpHeaders.UserAgent, "AtenaSync/0.1")
            }
            if (response.status.value !in 200..299) {
                log.debug("hub presence pull skipped: HTTP {}", response.status.value)
                return
            }
            response.body<PresenceListDto>().devices
        }.getOrElse {
            log.debug("hub presence pull failed: {}", it.message)
            emptyList()
        }
        val myId = database.deviceId()
        for (item in list) {
            if (item.deviceId.isBlank() || item.deviceId == myId) continue
            if (item.lanHost.isBlank() || item.lanPort <= 0) continue
            remember(item.deviceId, item.lanHost, item.lanPort, item.deviceName)
        }
    }

    private suspend fun probeStoredEndpoints() {
        val myId = database.deviceId()
        val targets = database.listLanEndpoints()
            .filter { it.deviceId != myId && it.host.isNotBlank() && it.port > 0 }
        for (ep in targets) {
            val ok = ping(httpBaseUrl(ep.host, ep.port))
            if (!ok) continue
            val peer = DiscoveredPeer(
                deviceId = ep.deviceId,
                deviceName = ep.deviceName.ifBlank { ep.deviceId },
                host = ep.host,
                port = ep.port
            )
            peers.upsert(peer)
            connections.upsert(
                LinkCandidate(
                    id = ConnectionManager.lanId(ep.deviceId),
                    kind = LinkKind.LAN,
                    available = true,
                    label = peer.deviceName,
                    peerHost = ep.host,
                    peerPort = ep.port,
                    peerDeviceId = ep.deviceId,
                    batteryImpact = 5
                )
            )
            database.upsertLanEndpoint(ep.deviceId, ep.host, ep.port, peer.deviceName)
            log.info("LAN endpoint alive: {} at {}:{}", peer.deviceName, ep.host, ep.port)
        }
    }

    /** Short reachability check used before a full LAN sync hop. */
    suspend fun ping(baseUrl: String, token: String = database.authToken()): Boolean =
        withContext(Dispatchers.IO) {
            runCatching {
                val response = http.get("${baseUrl.trimEnd('/')}/api/v1/ping") {
                    timeout {
                        connectTimeoutMillis = 1_000
                        requestTimeoutMillis = 1_500
                    }
                    if (token.isNotBlank()) {
                        header(HttpHeaders.Authorization, "Bearer $token")
                    }
                }
                response.status == HttpStatusCode.OK
            }.getOrDefault(false)
        }

    @Serializable
    data class PresenceDto(
        val deviceId: String = "",
        val deviceName: String = "",
        val lanHost: String = "",
        val lanPort: Int = 0,
        val at: Long = 0L
    )

    @Serializable
    data class PresenceListDto(
        val devices: List<PresenceDto> = emptyList()
    )
}

data class LanEndpoint(
    val deviceId: String,
    val host: String,
    val port: Int,
    val deviceName: String = "",
    val updatedAt: Long = 0L
)
