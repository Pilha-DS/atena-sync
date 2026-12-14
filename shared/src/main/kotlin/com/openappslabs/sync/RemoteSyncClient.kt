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

import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.timeout
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import kotlinx.serialization.json.Json
import org.slf4j.LoggerFactory

class RemoteSyncClient {

    private val log = LoggerFactory.getLogger(RemoteSyncClient::class.java)

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = true
    }

    private val http = HttpClient(CIO) {
        expectSuccess = false
        install(ContentNegotiation) { json(json) }
        install(HttpTimeout) {
            connectTimeoutMillis = 2_000
            requestTimeoutMillis = 15_000
            socketTimeoutMillis = 15_000
        }
    }

    /**
     * Reachability only: any answer below 5xx proves the server is up, so a
     * hub that does not implement `/health` is not mistaken for a dead one.
     * Used to keep a dead hub out of the sync mutex.
     */
    suspend fun reachable(baseUrl: String, timeoutMs: Long = 2_000L): Boolean = runCatching {
        val response = http.get("${baseUrl.trimEnd('/')}/health") {
            timeout {
                connectTimeoutMillis = 1_000
                requestTimeoutMillis = timeoutMs
            }
        }
        response.status.value < 500
    }.getOrDefault(false)

    suspend fun ping(baseUrl: String, token: String = ""): Boolean {
        return runCatching {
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

    /** Reads a paired peer's private AP info, authenticated by the pairing token. */
    suspend fun apInfo(baseUrl: String, token: String, peerId: String = ""): ApInfoResponse? =
        runCatching {
            val query = if (peerId.isNotBlank()) {
                "?peer=" + java.net.URLEncoder.encode(peerId, "UTF-8")
            } else {
                ""
            }
            val response = http.get("${baseUrl.trimEnd('/')}/v1/ap$query") {
                timeout {
                    connectTimeoutMillis = 1_000
                    requestTimeoutMillis = 2_000
                }
                if (token.isNotBlank()) {
                    header(HttpHeaders.Authorization, "Bearer $token")
                }
            }
            if (response.status.value !in 200..299) null else response.body<ApInfoResponse>()
        }.getOrNull()

    /**
     * Two-way reachability: asks the peer to call us back so both directions
     * are exercised. Falls back to a one-way ping on older peers that do not
     * know `/v1/peer/probe` (inbound then stays unknown).
     */
    suspend fun probe(
        baseUrl: String,
        token: String,
        fromHost: String,
        fromPort: Int,
        timeoutMs: Long = 2_000
    ): ProbeResult {
        val started = System.nanoTime()
        val result = runCatching {
            val response = http.post("${baseUrl.trimEnd('/')}/v1/peer/probe") {
                timeout { requestTimeoutMillis = timeoutMs }
                if (token.isNotBlank()) {
                    header(HttpHeaders.Authorization, "Bearer $token")
                }
                contentType(ContentType.Application.Json)
                setBody(
                    ProbeRequest(
                        fromDeviceId = "",
                        fromHost = fromHost,
                        fromPort = fromPort,
                        reverse = true,
                        at = System.currentTimeMillis()
                    )
                )
            }
            val latencyOut = (System.nanoTime() - started) / 1_000_000L
            if (response.status.value in 200..299) {
                val body = response.body<ProbeResponse>()
                ProbeResult(
                    reachableOut = true,
                    reachableIn = body.reverseOk,
                    latencyOutMs = latencyOut,
                    latencyInMs = body.reverseLatencyMs.takeIf { it > 0 } ?: 0L
                )
            } else if (response.status.value == 404 || response.status.value == 405) {
                ProbeResult(reachableOut = true, reachableIn = false, latencyOutMs = latencyOut, legacyPeer = true)
            } else {
                ProbeResult()
            }
        }.getOrElse {
            log.debug("probe {} failed: {}", baseUrl, it.message)
            ProbeResult()
        }
        if (!result.reachableOut) {
            // Old peers may block the new route; a ping still proves outbound.
            val ok = ping(baseUrl, token)
            val latency = (System.nanoTime() - started) / 1_000_000L
            return ProbeResult(reachableOut = ok, reachableIn = false, latencyOutMs = latency, legacyPeer = ok)
        }
        return result
    }

    suspend fun sync(
        baseUrl: String,
        token: String,
        request: SyncRequest,
        path: String = PATH_JOTTER,
        timeoutMs: Long = TIMEOUT_HUB_MS
    ): Pair<SyncResponse, Long> {
        val started = System.nanoTime()
        val url = baseUrl.trimEnd('/') + path
        val response = http.post(url) {
            timeout { requestTimeoutMillis = timeoutMs }
            header(HttpHeaders.Authorization, "Bearer $token")
            contentType(ContentType.Application.Json)
            setBody(request)
        }
        val latencyMs = (System.nanoTime() - started) / 1_000_000L
        if (response.status == HttpStatusCode.Unauthorized) {
            throw RemoteSyncException("unauthorized")
        }
        if (response.status.value >= 400) {
            val body = runCatching { response.bodyAsText() }.getOrDefault("")
            throw RemoteSyncException("remote sync failed: HTTP ${response.status.value} $body")
        }
        val payload = response.body<SyncResponse>()
        log.debug("remote sync ok in {} ms cursor={} path={}", latencyMs, payload.cursor, path)
        return payload to latencyMs
    }

    suspend fun syncAgenda(
        baseUrl: String,
        token: String,
        request: AgendaSyncRequest,
        path: String = PATH_AGENDA,
        timeoutMs: Long = TIMEOUT_HUB_MS
    ): Pair<AgendaSyncResponse, Long> {
        val started = System.nanoTime()
        val url = baseUrl.trimEnd('/') + path
        val response = http.post(url) {
            timeout { requestTimeoutMillis = timeoutMs }
            header(HttpHeaders.Authorization, "Bearer $token")
            contentType(ContentType.Application.Json)
            setBody(request)
        }
        val latencyMs = (System.nanoTime() - started) / 1_000_000L
        if (response.status == HttpStatusCode.Unauthorized) {
            throw RemoteSyncException("unauthorized")
        }
        if (response.status.value >= 400) {
            val body = runCatching { response.bodyAsText() }.getOrDefault("")
            throw RemoteSyncException("remote agenda sync failed: HTTP ${response.status.value} $body")
        }
        return response.body<AgendaSyncResponse>() to latencyMs
    }

    suspend fun syncAgendaTimers(
        baseUrl: String,
        token: String,
        request: AgendaTimerSyncRequest,
        path: String = PATH_AGENDA_TIMERS,
        timeoutMs: Long = TIMEOUT_HUB_MS
    ): Pair<AgendaTimerSyncResponse, Long> {
        val started = System.nanoTime()
        val url = baseUrl.trimEnd('/') + path
        val response = http.post(url) {
            timeout { requestTimeoutMillis = timeoutMs }
            header(HttpHeaders.Authorization, "Bearer $token")
            contentType(ContentType.Application.Json)
            setBody(request)
        }
        val latencyMs = (System.nanoTime() - started) / 1_000_000L
        if (response.status == HttpStatusCode.Unauthorized) {
            throw RemoteSyncException("unauthorized")
        }
        if (response.status.value >= 400) {
            val body = runCatching { response.bodyAsText() }.getOrDefault("")
            throw RemoteSyncException("remote agenda-timers sync failed: HTTP ${response.status.value} $body")
        }
        return response.body<AgendaTimerSyncResponse>() to latencyMs
    }

    fun close() {
        http.close()
    }

    // --- Atena Protocol v1: universal streams ----------------------------

    /**
     * Streams the peer holds. `null` means "could not ask" (unreachable, old
     * peer), which must not be confused with "peer has nothing".
     */
    suspend fun listAppStreams(
        baseUrl: String,
        token: String,
        path: String = PATH_APPS,
        timeoutMs: Long = TIMEOUT_LAN_MS,
        emptyOnNotFound: Boolean = true
    ): List<AppStreamSummaryDto>? {
        return runCatching {
            val response = http.get("${baseUrl.trimEnd('/')}$path") {
                timeout { requestTimeoutMillis = timeoutMs }
                header(HttpHeaders.Authorization, "Bearer $token")
            }
            when (response.status) {
                HttpStatusCode.OK -> response.body<AppStreamListResponse>().streams
                // An old peer without the route has nothing to trade; an old
                // hub must not be mistaken for an empty one, or the lane would
                // "push" every stream into a 404.
                HttpStatusCode.NotFound -> if (emptyOnNotFound) emptyList() else null
                else -> null
            }
        }.onFailure { log.debug("list app streams on {} failed: {}", baseUrl, it.message) }
            .getOrNull()
    }

    suspend fun pullAppStream(
        baseUrl: String,
        token: String,
        appId: String,
        atenaId: String,
        path: String = PATH_APPS,
        timeoutMs: Long = TIMEOUT_LAN_MS
    ): AppStreamDto? = runCatching {
        val response = http.get("${baseUrl.trimEnd('/')}$path/$appId/$atenaId") {
            timeout { requestTimeoutMillis = timeoutMs }
            header(HttpHeaders.Authorization, "Bearer $token")
        }
        when (response.status) {
            HttpStatusCode.OK -> response.body<AppStreamDto>()
            else -> null
        }
    }.onFailure { log.debug("pull {}/{} from {} failed: {}", appId, atenaId, baseUrl, it.message) }
        .getOrNull()

    /**
     * Sends one snapshot. A `409` is not an error: it means the peer already
     * has a different winner, and the next pull converges the other way.
     */
    suspend fun pushAppStream(
        baseUrl: String,
        token: String,
        snapshot: AppStreamDto,
        path: String = PATH_APPS,
        timeoutMs: Long = TIMEOUT_LAN_MS
    ): Boolean {
        val url = "${baseUrl.trimEnd('/')}$path/${snapshot.appId}/${snapshot.atenaId}"
        return runCatching {
            val response = if (snapshot.deleted) {
                http.delete("$url?updatedAt=${snapshot.updatedAt}") {
                    timeout { requestTimeoutMillis = timeoutMs }
                    header(HttpHeaders.Authorization, "Bearer $token")
                }
            } else {
                http.post(url) {
                    timeout { requestTimeoutMillis = timeoutMs }
                    header(HttpHeaders.Authorization, "Bearer $token")
                    contentType(ContentType.Application.Json)
                    setBody(
                        AppStreamPushRequest(
                            contract = snapshot.contract,
                            updatedAt = snapshot.updatedAt,
                            originDeviceId = snapshot.originDeviceId,
                            data = snapshot.data,
                            securityProfile = snapshot.securityProfile,
                            securityVersion = snapshot.securityVersion
                        )
                    )
                }
            }
            response.status.value in 200..299 ||
                response.status == HttpStatusCode.Conflict ||
                response.status == HttpStatusCode.NotFound
        }.onFailure { log.debug("push {}/{} to {} failed: {}", snapshot.appId, snapshot.atenaId, baseUrl, it.message) }
            .getOrDefault(false)
    }

    companion object {
        const val PATH_JOTTER = "/api/v1/sync"
        const val PATH_AGENDA = "/api/v1/tools/agenda/sync"
        const val PATH_AGENDA_TIMERS = "/api/v1/tools/agenda/timers/sync"
        const val PATH_APPS = "/v1/apps"
        /** The hub serves the same contract under its versioned prefix. */
        const val PATH_HUB_APPS = "/api/v1/apps"
        const val TIMEOUT_LAN_MS = 8_000L
        /**
         * Budget of one hub hop that runs inside the sync mutex. The hub is one
         * server on the internet: letting a hop use the full 15 s froze every
         * LAN and app request behind it while the server was down.
         */
        const val TIMEOUT_HUB_HOP_MS = 4_000L
        const val TIMEOUT_HUB_MS = 10_000L
    }
}

class RemoteSyncException(message: String) : Exception(message)

/**
 * Outcome of a two-way probe. [legacyPeer] means the peer answered an older
 * route, so the inbound direction could not be proven.
 */
data class ProbeResult(
    val reachableOut: Boolean = false,
    val reachableIn: Boolean = false,
    val latencyOutMs: Long = 0L,
    val latencyInMs: Long = 0L,
    val legacyPeer: Boolean = false
)
