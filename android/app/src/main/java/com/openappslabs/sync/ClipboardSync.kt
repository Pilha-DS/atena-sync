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
import io.ktor.client.content.LocalFileContent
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
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import io.ktor.utils.io.jvm.javaio.toInputStream
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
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
    private val transferState: TransferStateStore = TransferStateStore(config.dataDir.resolve("transfer-state.json")),
    /** Test seam: persists the pull cursor. Must succeed before memory advances. */
    private val persistCursor: (peerDeviceId: String, cursor: Long, stream: String) -> Unit = { peer, cursor, stream ->
        database.setPeerPullCursor(peer, cursor, stream)
    },
    private val clock: () -> Long = { System.currentTimeMillis() },
    http: HttpClient? = null
) {
    private val log = LoggerFactory.getLogger(ClipboardSync::class.java)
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

    init {
        blobs.addReferenceProvider { transferState.protectedBlobIds() }
    }

    /** Hub relay: the only lane when the peer is on another network. */
    @Volatile
    private var relay: RelayClipboard? = null

    /** One warning per peer, not one per item, when the direct lane is down. */
    private val warned = HashMap<String, Long>()

    fun attachRelay(value: RelayClipboard?) {
        relay = value
    }

    /** Falhas seguidas por item, para que um blob perdido não trave a fila. */
    private val blobFailures = HashMap<String, Int>()

    fun start() {
        if (!config.clipboardEnabled || job?.isActive == true) return
        job = scope.launch {
            while (scope.isActive && job?.isActive == true) {
                runCatching { pullAll() }
                    .onFailure { log.debug("clipboard pull failed: {}", it.message) }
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
                    client().post("$base/v1/clipboard/publish") {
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

    internal suspend fun pullAll() {
        if (clipboard.isPaused()) return
        val ownId = database.deviceId()
        transferState.pruneFailedItems(clock(), TransferStateStore.DEFAULT_FAILED_RETENTION_MS)
        transferState.pruneTransfers(
            staging = config.dataDir.resolve("relay-incoming"),
            now = clock()
        )
        // Recovery of failed items is separate from processing new items: a
        // suspended payload never stops the queue from advancing.
        runCatching { retryFailedItems(peers.all(), ownId) }
            .onFailure { log.debug("failed clipboard item recovery error: {}", it.message) }
        for (peer in peers.all()) {
            val base = baseUrl(peer)
            val since = cursorFor(peer.deviceId)
            val response = runCatching {
                client().get("$base/v1/clipboard") {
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
                    // payload sumiu de vez, desiste para não travar a fila,
                    // mas mantém o registro recuperável no estado durável.
                    if (!giveUpOnBlob(peer.deviceId, item)) break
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
            if (consumed > 0L) {
                val consumedItems = body.items.take(consumed.toInt())
                val lastSeq = consumedItems.lastOrNull()?.syncSeq?.takeIf { it > 0L }
                val nextCursor = maxOf(since, lastSeq ?: (since + consumed))
                rememberCursor(peer.deviceId, nextCursor)
            }
        }
    }

    /** Retries recoverable clipboard failures independently of new items. */
    private suspend fun retryFailedItems(peerList: List<DiscoveredPeer>, ownId: String) {
        if (peerList.isEmpty()) return
        val now = clock()
        for (peer in peerList) {
            val base = baseUrl(peer)
            for (failed in transferState.failedItems(peer.deviceId)) {
                if (now < failed.nextRetryAt) continue
                val item = failed.item
                if (item.originDeviceId == ownId) {
                    transferState.removeFailedItem(peer.deviceId, item.itemId)
                    continue
                }
                val local = ensureLocalBlob(base, item)
                if (local == null) {
                    transferState.recordFailedItem(
                        peer.deviceId,
                        item,
                        failed.attempts + 1,
                        "blob still unavailable",
                        clock()
                    )
                    continue
                }
                val recorded = clipboard.publish(local).item
                transferState.removeFailedItem(peer.deviceId, item.itemId)
                blobFailures.remove(item.itemId)
                if (!recorded.applied && config.clipboardAutoApply &&
                    clipboard.isNewestRemote(recorded.itemId, ownId)
                ) {
                    val applied = applier?.applyRemote(recorded) ?: false
                    if (applied) clipboard.markApplied(recorded.itemId)
                }
            }
        }
    }

    /** Cursor persistido: um restart não deve refazer o pull e reaplicar o histórico. */
    internal fun cursorFor(peerDeviceId: String): Long =
        cursors[peerDeviceId] ?: database.peerPullCursor(peerDeviceId, SyncStreams.CLIPBOARD)

    /**
     * Persists first and only then updates memory. A failing SQLite write
     * leaves the in-memory cursor at the durable value, so no item is skipped.
     */
    internal fun rememberCursor(peerDeviceId: String, cursor: Long) {
        persistCursor(peerDeviceId, cursor, SyncStreams.CLIPBOARD)
        cursors[peerDeviceId] = cursor
    }

    /**
     * Counts consecutive failures for an item. At the limit the item stops
     * blocking the queue, but a recoverable failure record is persisted.
     */
    private fun giveUpOnBlob(peerDeviceId: String, item: ClipboardItemDto): Boolean {
        val itemId = item.itemId
        val attempts = (blobFailures[itemId] ?: 0) + 1
        blobFailures[itemId] = attempts
        if (attempts < MAX_BLOB_ATTEMPTS) return false
        val recorded = transferState.recordFailedItem(
            peerDeviceId,
            item,
            attempts,
            "blob unavailable",
            clock()
        )
        if (recorded == null) {
            // The failure record is the durable permission to skip this item
            // and advance the cursor. Without it, keep the cursor behind so
            // a restart never loses the item.
            log.warn("clipboard item {} could not be marked recoverable; keeping cursor", itemId)
            blobFailures[itemId] = MAX_BLOB_ATTEMPTS
            return false
        }
        blobFailures.remove(itemId)
        log.warn("clipboard item {} suspended after {} attempts; kept for recovery", itemId, attempts)
        return true
    }

    /** Downloads the payload before the item is applied, if it is missing. */
    private suspend fun ensureLocalBlob(base: String, item: ClipboardItemDto): ClipboardItemDto? {
        if (item.skipped) return item
        for (blob in item.fileBlobs()) {
            if (blob.blobId.isBlank()) continue
            // An existing file with the right name may be corrupt; only trust
            // it when its SHA-256 still matches, otherwise download again and
            // let putStream replace it atomically.
            if (blobs.isIntact(blob.blobId)) continue
            val response = runCatching {
                client().get("$base/v1/blobs/${blob.blobId}") {
                    token()
                    timeout { requestTimeoutMillis = 60_000 }
                }
            }.getOrNull() ?: return null
            if (response.status != HttpStatusCode.OK) return null
            val stored = runCatching {
                response.bodyAsChannel().toInputStream().use { input ->
                    blobs.putStream(input, blob.blobId).getOrThrow()
                }
            }.isSuccess
            if (!stored) {
                log.warn("blob {} from {} is corrupt or unreadable", blob.blobId, base)
                return null
            }
            // The blob arrived (and was hash-validated) through the direct
            // lane: mark any matching relay transfer completed so the Hub
            // lane does not keep requesting its missing intervals.
            runCatching {
                transferState.noteIncomingValidated(
                    blob.blobId,
                    blobs.size(blob.blobId),
                    RelayClipboard.CHUNK_BYTES,
                    clock()
                )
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
            if (!blobs.isIntact(blob.blobId)) return null
            val file = blobs.path(blob.blobId) ?: return null
            val response = runCatching {
                client().post("$base/v1/blobs") {
                    token()
                    header("X-Atena-Sha256", blob.blobId)
                    setBody(LocalFileContent(file.toFile(), ContentType.Application.OctetStream))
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
