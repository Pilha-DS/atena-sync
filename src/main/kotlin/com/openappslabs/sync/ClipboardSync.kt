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

    /** Hub relay: the only lane when the peer is on another network. */
    @Volatile
    private var relay: RelayClipboard? = null

    /** One warning per peer, not one per item, when the direct lane is down. */
    private val warned = HashMap<String, Long>()

    fun attachRelay(value: RelayClipboard) {
        relay = value
    }

    /** Falhas seguidas por item, para que um blob perdido não trave a fila. */
    private val blobFailures = HashMap<String, Int>()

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
        // The relay copy leaves right away: it is what makes the item cross
        // when the peer is on another network, where the direct POST below
        // can only fail.
        relay?.publish(item)
        scope.launch {
            for (peer in peers.all()) {
                val base = baseUrl(peer)
                runCatching {
                    val stored = ensureBlob(peer, base, item)
                    if (stored == null) {
                        log.debug("peer {} refused blob for {}", peer.deviceId, item.itemId)
                        noteDirectFailure(peer.deviceId, null)
                        continue
                    }
                    http.post("$base/v1/clipboard/publish") {
                        token()
                        contentType(ContentType.Application.Json)
                        setBody(stored)
                    }
                }.onFailure {
                    log.debug("publish to {} failed: {}", peer.deviceId, it.message)
                    noteDirectFailure(peer.deviceId, it)
                }
            }
        }
    }

    private suspend fun pullAll() {
        if (clipboard.isPaused()) return
        val ownId = database.deviceId()
        for (peer in peers.all()) {
            val base = baseUrl(peer)
            val since = cursorFor(peer.deviceId)
            val response = runCatching {
                http.get("$base/v1/clipboard") {
                    token()
                    parameter("since", since)
                    parameter("limit", 100)
                }
            }.onFailure { noteDirectFailure(peer.deviceId, it) }.getOrNull() ?: continue
            if (response.status != HttpStatusCode.OK) {
                noteDirectFailure(peer.deviceId, null)
                continue
            }
            val body = runCatching { response.body<ClipboardItemsResponse>() }.getOrNull() ?: continue

            // O cursor só avança sobre o que foi realmente consumido: um item
            // cujo blob ainda não chegou precisa voltar no próximo ciclo, em
            // vez de ser pulado para sempre.
            var consumed = 0L
            // A pull brings a batch: every item is stored, but only the newest
            // one reaches the clipboard. Checking per item applies the whole
            // batch, because each one is "the newest" until the next is stored.
            val landmarks = mutableListOf<ClipboardItemDto>()
            for (item in body.items) {
                if (item.originDeviceId == ownId) {
                    consumed++
                    continue
                }
                val local = ensureLocalBlob(base, item)
                if (local == null) {
                    // Blob indisponível agora: tenta de novo depois. Se o
                    // payload sumiu de vez, desiste para não travar a fila.
                    if (!giveUpOnBlob(item.itemId)) break
                    consumed++
                    continue
                }
                blobFailures.remove(item.itemId)
                // Register the pulled item locally first: the history and
                // markApplied below only see rows that exist in this database.
                val recorded = clipboard.publish(local).item
                landmarks += recorded
                consumed++
            }
            val last = landmarks.lastOrNull()
            // With autoapply off the item still appears in the history; the
            // user decides when it lands on the local clipboard.
            if (last != null && !last.applied && config.clipboardAutoApply &&
                clipboard.isNewestRemote(last.itemId, ownId)
            ) {
                val applied = applier?.applyRemote(last) ?: false
                if (applied) clipboard.markApplied(last.itemId)
            }
            if (consumed > 0L) rememberCursor(peer.deviceId, since + consumed)
        }
    }

    /** Cursor persistido: um restart não deve refazer o pull e reaplicar o histórico. */
    private fun cursorFor(peerDeviceId: String): Long =
        cursors[peerDeviceId] ?: database.peerPullCursor(peerDeviceId, SyncStreams.CLIPBOARD)

    private fun rememberCursor(peerDeviceId: String, cursor: Long) {
        cursors[peerDeviceId] = cursor
        database.setPeerPullCursor(peerDeviceId, cursor, SyncStreams.CLIPBOARD)
    }

    /** Conta falhas seguidas do mesmo blob; a partir do limite, o item é dado por perdido. */
    private fun giveUpOnBlob(itemId: String): Boolean {
        val attempts = (blobFailures[itemId] ?: 0) + 1
        blobFailures[itemId] = attempts
        if (attempts < MAX_BLOB_ATTEMPTS) return false
        log.warn("clipboard item {} skipped: blob unavailable after {} attempts", itemId, attempts)
        return true
    }

    /** Downloads the payload before the item is applied, if it is missing. */
    private suspend fun ensureLocalBlob(base: String, item: ClipboardItemDto): ClipboardItemDto? {
        if (item.skipped) return item
        for (blob in item.fileBlobs()) {
            if (blob.blobId.isBlank() || blobs.exists(blob.blobId)) continue
            val response = runCatching {
                http.get("$base/v1/blobs/${blob.blobId}") {
                    token()
                    timeout { requestTimeoutMillis = 60_000 }
                }
            }.getOrNull() ?: return null
            if (response.status != HttpStatusCode.OK) return null
            val bytes = runCatching { response.bodyAsBytes() }.getOrNull() ?: return null
            val stored = blobs.put(bytes, blob.blobId).isSuccess
            if (!stored) {
                log.warn("blob {} from {} is corrupt", blob.blobId, base)
                return null
            }
        }
        return item
    }

    /** Uploads the payload when the peer does not have it yet. */
    private suspend fun ensureBlob(
        peer: DiscoveredPeer,
        base: String,
        item: ClipboardItemDto
    ): ClipboardItemDto? {
        if (item.skipped) return item
        for (blob in item.fileBlobs()) {
            if (blob.blobId.isBlank()) continue
            val file = blobs.path(blob.blobId) ?: return null
            val bytes = Files.readAllBytes(file)
            val response = runCatching {
                http.post("$base/v1/blobs") {
                    token()
                    header("X-Atena-Sha256", blob.blobId)
                    contentType(ContentType.Application.OctetStream)
                    setBody(bytes)
                    timeout { requestTimeoutMillis = 60_000 }
                }
            }.getOrNull() ?: return null
            if (response.status != HttpStatusCode.OK) return null
        }
        return item
    }

    private fun baseUrl(peer: DiscoveredPeer): String = peer.baseUrl()

    /**
     * The direct lane is the fast one, but it only works when the peer is
     * reachable. Saying so once per peer turns a silent hole into a diagnosis:
     * without it, a device on another network looks like it simply ignores the
     * clipboard.
     */
    private fun noteDirectFailure(peerDeviceId: String, error: Throwable?) {
        val now = System.currentTimeMillis()
        val last = warned[peerDeviceId] ?: 0L
        if (now - last < WARN_INTERVAL_MS) return
        warned[peerDeviceId] = now
        val reason = error?.message?.takeIf { it.isNotBlank() } ?: "no route"
        if (relay == null) {
            log.warn("clipboard: peer {} is unreachable ({}) and no hub is configured", peerDeviceId, reason)
        } else {
            log.info("clipboard: peer {} is unreachable ({}) — the relay carries it", peerDeviceId, reason)
        }
    }

    private fun io.ktor.client.request.HttpRequestBuilder.token() {
        header(HttpHeaders.Authorization, "Bearer ${database.authToken()}")
    }

    companion object {
        /** Fast enough to feel instant, cheap enough for a battery. */
        const val PULL_INTERVAL_MS = 1_500L

        /** ~30s de tentativas antes de descartar um payload que não chega. */
        private const val MAX_BLOB_ATTEMPTS = 20

        /** One warning per peer per five minutes is enough to be noticed. */
        private const val WARN_INTERVAL_MS = 5 * 60 * 1000L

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
