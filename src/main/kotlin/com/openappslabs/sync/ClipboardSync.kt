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
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsBytes
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import org.slf4j.LoggerFactory
import java.nio.file.Files

/**
 * Moves clipboard entries between this daemon and its peers.
 *
 * The database is the source of truth: each side keeps a cursor per peer and
 * pulls with `?since=`, so a missed packet costs a re-read, not data. Blobs
 * are uploaded before the item that references them, which means a peer never
 * sees a dangling [ClipboardItemDto.blobId].
 */
/** Who writes a remote item into the local clipboard: the desktop watcher, or the Android app. */
fun interface ClipboardApplier {
    fun applyRemote(item: ClipboardItemDto): Boolean
}

class ClipboardSync(
    private val database: Database,
    private val peers: PeerRegistry,
    private val clipboard: ClipboardService,
    private val blobs: BlobStore,
    private val applier: ClipboardApplier?,
    private val config: Config,
    private val scope: CoroutineScope,
    private val http: HttpClient = defaultClient()
) {
    private val log = LoggerFactory.getLogger(ClipboardSync::class.java)
    private val cursors = HashMap<String, Long>()

    fun start() {
        if (!config.clipboardEnabled) return
        scope.launch {
            while (scope.isActive) {
                runCatching { pullAll() }
                    .onFailure { log.debug("clipboard pull failed: {}", it.message) }
                delay(PULL_INTERVAL_MS)
            }
        }
    }

    /** Pushes a freshly captured item to every known peer. */
    fun publishToPeers(item: ClipboardItemDto) {
        if (!config.clipboardEnabled) return
        scope.launch {
            for (peer in peers.all()) {
                val base = baseUrl(peer)
                runCatching {
                    val stored = ensureBlob(peer, base, item)
                    if (stored == null) {
                        log.debug("peer {} refused blob for {}", peer.deviceId, item.itemId)
                        continue
                    }
                    http.post("$base/v1/clipboard/publish") {
                        token()
                        contentType(ContentType.Application.Json)
                        setBody(stored)
                    }
                }.onFailure { log.debug("publish to {} failed: {}", peer.deviceId, it.message) }
            }
        }
    }

    private suspend fun pullAll() {
        if (clipboard.isPaused()) return
        val ownId = database.deviceId()
        for (peer in peers.all()) {
            val base = baseUrl(peer)
            val since = cursors[peer.deviceId] ?: 0L
            val response = runCatching {
                http.get("$base/v1/clipboard") {
                    token()
                    parameter("since", since)
                    parameter("limit", 100)
                }
            }.getOrNull() ?: continue
            if (response.status != HttpStatusCode.OK) continue
            val body = runCatching { response.body<ClipboardItemsResponse>() }.getOrNull() ?: continue

            for (item in body.items) {
                if (item.originDeviceId == ownId) continue
                val local = ensureLocalBlob(base, item) ?: continue
                // Register the pulled item locally first: the history and
                // markApplied below only see rows that exist in this database.
                val recorded = clipboard.publish(local).item
                // With autoapply off the item still appears in the history;
                // the user decides when it lands on the local clipboard.
                if (!recorded.applied && config.clipboardAutoApply) {
                    val applied = applier?.applyRemote(recorded) ?: false
                    if (applied) clipboard.markApplied(recorded.itemId)
                }
            }
            if (body.nextSince > since) cursors[peer.deviceId] = body.nextSince
        }
    }

    /** Downloads the payload before the item is applied, if it is missing. */
    private suspend fun ensureLocalBlob(base: String, item: ClipboardItemDto): ClipboardItemDto? {
        if (item.skipped || item.blobId.isBlank() || blobs.exists(item.blobId)) return item
        val response = runCatching {
            http.get("$base/v1/blobs/${item.blobId}") {
                token()
                timeout { requestTimeoutMillis = 60_000 }
            }
        }.getOrNull() ?: return null
        if (response.status != HttpStatusCode.OK) return null
        val bytes = runCatching { response.bodyAsBytes() }.getOrNull() ?: return null
        return blobs.put(bytes, item.blobId).fold(
            onSuccess = { item },
            onFailure = {
                log.warn("blob {} from {} is corrupt: {}", item.blobId, base, it.message)
                null
            }
        )
    }

    /** Uploads the payload when the peer does not have it yet. */
    private suspend fun ensureBlob(
        peer: DiscoveredPeer,
        base: String,
        item: ClipboardItemDto
    ): ClipboardItemDto? {
        if (item.skipped || item.blobId.isBlank()) return item
        val file = blobs.path(item.blobId) ?: return null
        val bytes = Files.readAllBytes(file)
        val response = runCatching {
            http.post("$base/v1/blobs") {
                token()
                header("X-Atena-Sha256", item.blobId)
                contentType(ContentType.Application.OctetStream)
                setBody(bytes)
                timeout { requestTimeoutMillis = 60_000 }
            }
        }.getOrNull() ?: return null
        return if (response.status == HttpStatusCode.OK) item else null
    }

    private fun baseUrl(peer: DiscoveredPeer): String = peer.baseUrl()

    private fun io.ktor.client.request.HttpRequestBuilder.token() {
        header(HttpHeaders.Authorization, "Bearer ${database.authToken()}")
    }

    companion object {
        /** Fast enough to feel instant, cheap enough for a battery. */
        const val PULL_INTERVAL_MS = 1_500L

        private fun defaultClient(): HttpClient = HttpClient(CIO) {
            expectSuccess = false
            install(ContentNegotiation) {
                json(Json { ignoreUnknownKeys = true; encodeDefaults = true })
            }
            install(HttpTimeout) {
                connectTimeoutMillis = 2_000
                requestTimeoutMillis = 30_000
                socketTimeoutMillis = 30_000
            }
        }
    }
}
