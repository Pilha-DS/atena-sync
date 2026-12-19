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
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import org.slf4j.LoggerFactory

/** Who draws a remote notification on this device. */
fun interface NotificationApplier {
    fun applyRemote(item: NotificationItemDto): Boolean
}

/**
 * Moves notification entries between this daemon and its peers.
 *
 * Same cursor model as [ClipboardSync]: each side keeps a `since` per peer and
 * pulls what it has not seen. Pushing on publish keeps the latency low when the
 * peer can reach us; the pull loop covers the rest.
 */
class NotificationSync(
    private val database: Database,
    private val peers: PeerRegistry,
    private val notifications: NotificationService,
    private val applier: NotificationApplier?,
    private val config: Config,
    private val scope: CoroutineScope,
    http: HttpClient? = null
) {
    private val log = LoggerFactory.getLogger(NotificationSync::class.java)
    private val injectedHttp: HttpClient? = http
    @Volatile
    private var ownedHttp: HttpClient? = null
    @Volatile
    private var job: Job? = null

    private fun client(): HttpClient {
        injectedHttp?.let { return it }
        ownedHttp?.let { return it }
        return synchronized(this) {
            ownedHttp ?: defaultClient().also { ownedHttp = it }
        }
    }
    private val cursors = HashMap<String, Long>()

    /** Hub relay: the only lane when the peer is on another network. */
    @Volatile
    private var relay: RelayClipboard? = null

    fun attachRelay(value: RelayClipboard?) {
        relay = value
    }

    fun start() {
        if (!config.notificationsEnabled || job?.isActive == true) return
        job = scope.launch {
            while (scope.isActive && job?.isActive == true) {
                runCatching { pullAll() }
                    .onFailure { log.debug("notification pull failed: {}", it.message) }
                delay(PULL_INTERVAL_MS)
            }
        }
    }

    /** Stops the pull loop and releases the HTTP client created here. */
    fun stop() {
        job?.cancel()
        job = null
        val owned = synchronized(this) { ownedHttp.also { ownedHttp = null } }
        if (owned != null) runCatching { owned.close() }
    }

    fun publishToPeers(item: NotificationItemDto) {
        if (!config.notificationsEnabled) return
        // Same rule as the clipboard: the relay copy leaves right away, so a
        // peer on another network still gets the popup.
        relay?.publishNotification(item)
        scope.launch {
            for (peer in peers.all()) {
                val base = peer.baseUrl()
                runCatching {
                    client().post("$base/v1/notifications/publish") {
                        token()
                        contentType(ContentType.Application.Json)
                        setBody(item)
                    }
                }.onFailure { log.debug("publish to {} failed: {}", peer.deviceId, it.message) }
            }
        }
    }

    private suspend fun pullAll() {
        if (notifications.isPaused()) return
        // Send-only phone: it publishes its own popups and does not pull the
        // PC's history, so the list here stays just what this device wrote.
        if (!config.notificationsAutoApply) return
        val ownId = database.deviceId()
        for (peer in peers.all()) {
            val base = peer.baseUrl()
            val since = cursors[peer.deviceId] ?: 0L
            val response = runCatching {
                client().get("$base/v1/notifications") {
                    token()
                    parameter("since", since)
                    parameter("limit", 100)
                }
            }.getOrNull() ?: continue
            if (response.status != HttpStatusCode.OK) continue
            val body = runCatching { response.body<NotificationItemsResponse>() }.getOrNull() ?: continue

            for (item in body.items) {
                if (item.originDeviceId == ownId) continue
                val recorded = notifications.publish(item).item
                if (!recorded.applied && config.notificationsAutoApply &&
                    notifications.isNewestRemote(recorded.itemId, ownId)
                ) {
                    val applied = applier?.applyRemote(recorded) ?: false
                    if (applied) notifications.markApplied(recorded.itemId)
                }
            }
            if (body.nextSince > since) cursors[peer.deviceId] = body.nextSince
        }
    }

    private fun io.ktor.client.request.HttpRequestBuilder.token() {
        header(HttpHeaders.Authorization, "Bearer ${database.authToken()}")
    }

    companion object {
        const val PULL_INTERVAL_MS = 1_500L

        private fun defaultClient(): HttpClient = HttpClient(CIO) {
            expectSuccess = false
            install(ContentNegotiation) {
                json(Json { ignoreUnknownKeys = true; encodeDefaults = true })
            }
            install(HttpTimeout) {
                connectTimeoutMillis = 2_000
                requestTimeoutMillis = 15_000
                socketTimeoutMillis = 15_000
            }
        }
    }
}
