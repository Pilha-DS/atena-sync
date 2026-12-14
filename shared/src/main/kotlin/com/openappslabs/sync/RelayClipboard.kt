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

import com.openappslabs.atena.sdk.hub.HubRendezvousClient
import com.openappslabs.atena.sdk.model.RelayFrameDto
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import org.slf4j.LoggerFactory
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64

/**
 * Clipboard and notifications over the hub relay.
 *
 * [ClipboardSync] and [NotificationSync] need the peer's address to answer, so
 * they only work when both devices share a network. Two devices on different
 * LANs (or one on mobile data) have no route to each other; the relay is the
 * only lane left, and the notes already use it.
 *
 * The hub bounds every frame, so the payload never travels inside the item: it
 * goes first, as [CHUNK_BYTES] pieces, and the item frame comes last. The
 * receiver drains up to 200 frames per poll, so a 3 MB print costs one round
 * instead of one round per chunk. A frame lost in the middle is repaired by the
 * next catch-up, which asks for the payloads that are still missing.
 */
class RelayClipboard(
    private val database: Database,
    private val peers: PeerRegistry,
    private val clipboard: ClipboardService,
    private val notifications: NotificationService,
    private val blobs: BlobStore,
    private val clipboardApplier: ClipboardApplier?,
    private val notificationApplier: NotificationApplier?,
    private val config: Config,
    private val scope: CoroutineScope,
    /** Resolved late: the agent owns the hub client and outlives the wiring. */
    private val hub: () -> HubRendezvousClient?,
    /**
     * Paid traffic is off limits: the caller says when the current route is
     * metered (mobile data), and the relay then sends nothing. Receiving stays
     * as it is, because the peer is the one paying for that side.
     */
    private val metered: () -> Boolean = { false }
) {
    private val log = LoggerFactory.getLogger(RelayClipboard::class.java)
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val staging: Path = config.dataDir.resolve("relay-incoming")

    /** Items whose payload has not fully arrived yet, and since when. */
    private val pending = LinkedHashMap<String, PendingItem>()

    /** Where a payload stopped last round, so a big one resumes instead of restarting. */
    private val blobOffsets = HashMap<String, Long>()

    /** One answer at a time: a slow push must not stack with the next request. */
    private val answering = java.util.concurrent.atomic.AtomicBoolean(false)

    /** The pending "write this batch's last item to the clipboard" task. */
    @Volatile
    private var applyJob: Job? = null

    @Volatile
    private var job: Job? = null

    private data class PendingItem(val item: ClipboardItemDto, val since: Long)

    fun start() {
        if (!config.clipboardEnabled && !config.notificationsEnabled) return
        if (job != null) return
        job = scope.launch(Dispatchers.IO) {
            while (isActive) {
                runCatching { catchUpAll() }
                    .onFailure { log.debug("relay catch-up failed: {}", it.message) }
                runCatching { retryPending() }
                delay(CATCHUP_INTERVAL_MS)
            }
        }
    }

    fun stop() {
        job?.cancel()
        job = null
    }

    // --- Sending ---------------------------------------------------------

    /** A clipboard item captured here: payload first, then the item itself. */
    fun publish(item: ClipboardItemDto) {
        if (!config.clipboardEnabled) return
        if (metered()) {
            log.debug("relay: metered route, {} stays for Wi-Fi", item.itemId)
            return
        }
        scope.launch {
            for (target in targets()) pushItem(target, item)
        }
    }

    fun publishNotification(item: NotificationItemDto) {
        if (!config.notificationsEnabled) return
        if (metered()) return
        scope.launch {
            val payload = encode(RelayNotifFrame.serializer(), RelayNotifFrame(item = item)) ?: return@launch
            for (target in targets()) push(target, KIND_NOTIFICATION, payload)
        }
    }

    /**
     * Who the relay talks to: the LAN list is empty once the two devices are on
     * different networks, and that is exactly when the relay is the only lane.
     * The paired ids from the database keep working there.
     */
    private fun targets(): List<String> {
        val own = database.deviceId()
        return (peers.all().map { it.deviceId } + database.pairedDeviceIds())
            .filter { it.isNotBlank() && it != own }
            .distinct()
    }

    private suspend fun pushItem(toDeviceId: String, item: ClipboardItemDto, budget: Budget? = null) {
        val ready = fitText(toDeviceId, item) ?: return
        val body = encode(RelayClipItemFrame.serializer(), RelayClipItemFrame(item = ready)) ?: return
        if (!pushPayloads(toDeviceId, ready, budget)) return
        push(toDeviceId, KIND_ITEM, body)
    }

    /**
     * A text bigger than one frame would be dropped whole, so it travels as a
     * blob and the item frame carries only its id. Anything else stays inline.
     */
    private fun fitText(toDeviceId: String, item: ClipboardItemDto): ClipboardItemDto? {
        val frame = encode(RelayClipItemFrame.serializer(), RelayClipItemFrame(item = item)) ?: return null
        if (frame.length <= MAX_FRAME_CHARS) return item
        if (item.text.isBlank()) {
            log.warn("relay: item {} for {} does not fit a frame and has nothing to split", item.itemId, toDeviceId)
            return null
        }
        val bytes = item.text.toByteArray(Charsets.UTF_8)
        if (bytes.size > config.clipboardMaxBytes) {
            log.warn("relay: text of {} for {} is over the size limit and stays behind", item.itemId, toDeviceId)
            return null
        }
        val stored = blobs.put(bytes).getOrElse {
            log.warn("relay: storing the text of {} failed: {}", item.itemId, it.message)
            return null
        }
        log.debug("relay: text of {} goes as blob {}", item.itemId, stored)
        return item.copy(text = "", textRef = stored)
    }

    /** Every payload the item points at, in order, chunked to fit a frame. */
    private suspend fun pushPayloads(
        toDeviceId: String,
        item: ClipboardItemDto,
        budget: Budget? = null
    ): Boolean {
        if (item.skipped) return true
        val payloads = buildList {
            if (item.textRef.isNotBlank()) add(ClipboardBlobDto(blobId = item.textRef))
            addAll(item.fileBlobs())
        }
        for (blob in payloads) {
            if (blob.blobId.isBlank()) continue
            val path = blobs.path(blob.blobId) ?: run {
                log.debug("relay: payload {} of {} is gone", blob.blobId, item.itemId)
                return false
            }
            val total = Files.size(path)
            if (total > config.clipboardMaxBytes) continue
            // A payload bigger than one round's budget resumes where it stopped
            // instead of starting over, otherwise it would never fit.
            val resumeKey = "$toDeviceId:${blob.blobId}"
            var offset = blobOffsets[resumeKey] ?: 0L
            if (offset > total) offset = 0L
            Files.newInputStream(path).use { input ->
                input.skipNBytes(offset)
                val buffer = ByteArray(CHUNK_BYTES)
                while (offset < total) {
                    if (budget != null && budget.chunks <= 0) {
                        // One round should never fill the hub queue: the rest
                        // comes on the next round.
                        blobOffsets[resumeKey] = offset
                        log.debug("relay: chunk budget spent, {} resumes later", blob.blobId)
                        return false
                    }
                    val read = input.read(buffer)
                    if (read <= 0) break
                    val chunk = if (read == buffer.size) buffer else buffer.copyOf(read)
                    val frame = RelayClipBlobFrame(
                        blobId = blob.blobId,
                        offset = offset,
                        total = total,
                        data = Base64.getEncoder().encodeToString(chunk)
                    )
                    val payload = encode(RelayClipBlobFrame.serializer(), frame) ?: return false
                    if (!push(toDeviceId, KIND_BLOB, payload)) return false
                    budget?.let { it.chunks-- }
                    offset += read
                }
            }
            blobOffsets.remove(resumeKey)
        }
        return true
    }

    private suspend fun push(toDeviceId: String, kind: String, payload: String): Boolean {
        if (payload.length > MAX_FRAME_CHARS) {
            log.warn("relay: {} frame of {} chars does not fit", kind, payload.length)
            return false
        }
        val target = "$toDeviceId.relay"
        // A hub hiccup used to lose the frame for good: one retry is cheaper
        // than the whole item waiting for the next catch-up round.
        repeat(PUSH_ATTEMPTS) { attempt ->
            val client = hub()
            if (client != null && client.reachable()) {
                val delivered = runCatching {
                    client.pushFrame(
                        toDeviceId = target,
                        fromDeviceId = database.deviceId(),
                        kind = kind,
                        payload = payload
                    )
                }.onFailure { log.debug("relay: {} to {} failed: {}", kind, toDeviceId, it.message) }
                    .getOrDefault(false)
                if (delivered) return true
            }
            if (attempt < PUSH_ATTEMPTS - 1) delay(PUSH_BACKOFF_MS)
        }
        log.warn("relay: {} to {} not delivered after {} attempts", kind, toDeviceId, PUSH_ATTEMPTS)
        return false
    }

    // --- Receiving -------------------------------------------------------

    /** Handles a frame addressed to this daemon's relay inbox. */
    fun handle(frame: RelayFrameDto): Boolean = when (frame.kind) {
        KIND_BLOB -> {
            onChunk(frame)
            true
        }

        KIND_ITEM -> {
            onItem(frame)
            true
        }

        KIND_NOTIFICATION -> {
            onNotification(frame)
            true
        }

        KIND_CATCHUP -> {
            if (answering.compareAndSet(false, true)) {
                scope.launch {
                    try {
                        onCatchUp(frame)
                    } catch (error: Exception) {
                        log.debug("relay catch-up answer failed: {}", error.message)
                    } finally {
                        answering.set(false)
                    }
                }
            }
            true
        }

        else -> false
    }

    private fun onChunk(frame: RelayFrameDto) {
        val body = decode(RelayClipBlobFrame.serializer(), frame.payload) ?: return
        if (!SHA256.matches(body.blobId)) return
        if (body.total <= 0L || body.total > config.clipboardMaxBytes) return
        val bytes = runCatching { Base64.getDecoder().decode(body.data) }.getOrNull() ?: return
        if (body.offset < 0L || body.offset + bytes.size > body.total) return
        val file = staging.resolve("${body.blobId}.part")
        val complete = runCatching {
            Files.createDirectories(staging)
            RandomAccessFile(file.toFile(), "rw").use { raf ->
                raf.seek(body.offset)
                raf.write(bytes)
            }
            Files.size(file) >= body.total
        }.onFailure { log.debug("relay: staging {} failed: {}", body.blobId, it.message) }
            .getOrDefault(false)
        if (!complete) return
        val stored = blobs.put(Files.readAllBytes(file), body.blobId)
        Files.deleteIfExists(file)
        if (stored.isFailure) {
            log.debug("relay: payload {} is corrupt, asking again", body.blobId)
            return
        }
        // The payload may be the one an item is waiting for.
        retryPending()
    }

    private fun onItem(frame: RelayFrameDto) {
        val body = decode(RelayClipItemFrame.serializer(), frame.payload) ?: return
        val item = body.item
        if (item.originDeviceId == database.deviceId()) return
        advanceCursor(frame.fromDeviceId, item.createdAt, SyncStreams.CLIPBOARD_RELAY)
        if (!payloadsReady(item)) {
            // The payload frames come first, so a missing one means a lost
            // frame. Hold the item and ask for the payload on the next round.
            pending[item.itemId] = PendingItem(item, System.currentTimeMillis())
            log.debug("relay: item {} waits for its payload", item.itemId)
            return
        }
        apply(item)
    }

    private fun onNotification(frame: RelayFrameDto) {
        // The phone is send-only: it publishes its own popups and keeps no
        // remote history, so a pushed one is simply not stored.
        if (!config.notificationsAutoApply) return
        val body = decode(RelayNotifFrame.serializer(), frame.payload) ?: return
        val item = body.item
        if (item.originDeviceId == database.deviceId()) return
        advanceCursor(frame.fromDeviceId, item.createdAt, SyncStreams.NOTIFICATION_RELAY)
        val recorded = notifications.publish(item).item
        if (!recorded.applied && config.notificationsAutoApply &&
            notifications.isNewestRemote(recorded.itemId, database.deviceId())
        ) {
            val applied = notificationApplier?.applyRemote(recorded) ?: false
            if (applied) notifications.markApplied(recorded.itemId)
        }
    }

    private fun apply(rawItem: ClipboardItemDto) {
        val item = resolveText(rawItem)
        pending.remove(item.itemId)
        val recorded = clipboard.publish(item).item
        if (recorded.applied || !config.clipboardAutoApply) return
        // A catch-up delivers a batch frame by frame, so the item arriving now
        // is the newest only until the next frame lands. Waiting the burst out
        // keeps the clipboard on the last item; otherwise every historical item
        // would be written, and on Android the keyboard would republish each
        // write as a brand-new item of its own.
        applyJob?.cancel()
        applyJob = scope.launch {
            delay(APPLY_SETTLE_MS)
            if (!clipboard.isNewestRemote(recorded.itemId, database.deviceId())) return@launch
            val applied = clipboardApplier?.applyRemote(recorded) ?: false
            if (applied) clipboard.markApplied(recorded.itemId)
        }
    }

    /** Retries the items whose payload arrived after the item frame. */
    private fun retryPending() {
        if (pending.isEmpty()) return
        val now = System.currentTimeMillis()
        val ready = pending.values.filter { payloadsReady(it.item) }
        ready.forEach { apply(it.item) }
        val expired = pending.entries.filter { now - it.value.since > PENDING_TTL_MS }
        expired.forEach {
            pending.remove(it.key)
            log.warn("relay: item {} dropped, payload never arrived", it.key)
        }
    }

    /**
     * The peer asked what it is missing. The peer's own list of item ids is
     * the authority, so a gap left by a lost frame is repaired exactly: items
     * it already holds are not sent again, and payloads are only sent for the
     * items being sent now or for the ids it listed as missing.
     */
    private suspend fun onCatchUp(frame: RelayFrameDto) {
        val request = decode(RelayCatchUpFrame.serializer(), frame.payload) ?: return
        val to = frame.fromDeviceId
        if (to.isBlank() || to == database.deviceId()) return
        val budget = Budget(MAX_CHUNKS_PER_ROUND)

        for (blobId in request.missingBlobs.take(MAX_MISSING_PER_ROUND)) {
            if (!SHA256.matches(blobId)) continue
            val carrier = ClipboardItemDto(blobs = listOf(ClipboardBlobDto(blobId = blobId)))
            pushPayloads(to, carrier, budget)
        }
        if (config.clipboardEnabled) {
            val known = request.haveItemIds.toHashSet()
            val pendingItems = clipboard.listSince(0L, config.clipboardHistory).items
                .filter { it.originDeviceId != to && it.itemId.isNotBlank() && it.itemId !in known }
                .sortedBy { it.createdAt }
                .take(MAX_ITEMS_PER_ROUND)
            for (item in pendingItems) pushItem(to, item, budget)
        }
        if (config.notificationsEnabled) {
            val known = request.haveNotificationIds.toHashSet()
            val pendingNotes = notifications.listSince(0L, config.notificationsHistory).items
                .filter { it.originDeviceId != to && it.itemId.isNotBlank() && it.itemId !in known }
                .sortedBy { it.createdAt }
                .take(MAX_ITEMS_PER_ROUND)
            for (item in pendingNotes) {
                val payload = encode(RelayNotifFrame.serializer(), RelayNotifFrame(item = item)) ?: continue
                push(to, KIND_NOTIFICATION, payload)
            }
        }
    }

    /** Tells every peer where this replica stopped, and what it still lacks. */
    private suspend fun catchUpAll() {
        if (metered()) return
        val client = hub() ?: return
        if (!client.reachable()) return
        val targets = targets()
        if (targets.isEmpty()) return
        val own = database.deviceId()
        val missing = pending.values
            .flatMap { pending ->
                listOfNotNull(pending.item.textRef.takeIf { it.isNotBlank() }) +
                    pending.item.fileBlobs().map { it.blobId }
            }
            .filter { it.isNotBlank() && !blobs.exists(it) }
            .distinct()
        val haveItems = clipboard.listSince(0L, config.clipboardHistory).items
            .filter { it.originDeviceId != own }
            .map { it.itemId }
            .filter { it.isNotBlank() }
        val haveNotes = notifications.listSince(0L, config.notificationsHistory).items
            .filter { it.originDeviceId != own }
            .map { it.itemId }
            .filter { it.isNotBlank() }
        for (target in targets) {
            val request = RelayCatchUpFrame(
                sinceClipboard = database.peerPullCursor(target, SyncStreams.CLIPBOARD_RELAY),
                sinceNotifications = database.peerPullCursor(target, SyncStreams.NOTIFICATION_RELAY),
                missingBlobs = missing,
                haveItemIds = haveItems,
                haveNotificationIds = haveNotes
            )
            val payload = encode(RelayCatchUpFrame.serializer(), request) ?: continue
            push(target, KIND_CATCHUP, payload)
        }
    }

    private fun payloadsReady(item: ClipboardItemDto): Boolean =
        item.skipped ||
            ((item.textRef.isBlank() || blobs.exists(item.textRef)) &&
                item.fileBlobs().all { blobs.exists(it.blobId) })

    /** Brings back the text that travelled as a blob, before the item is used. */
    private fun resolveText(item: ClipboardItemDto): ClipboardItemDto {
        if (item.textRef.isBlank()) return item
        val path = blobs.path(item.textRef) ?: return item
        val text = runCatching { String(Files.readAllBytes(path), Charsets.UTF_8) }
            .onFailure { log.debug("relay: text blob {} unreadable: {}", item.textRef, it.message) }
            .getOrNull() ?: return item
        return item.copy(text = text, textRef = "")
    }

    /** Frames one catch-up round may spend, so the hub queue never fills. */
    private class Budget(var chunks: Int)

    private fun advanceCursor(peerDeviceId: String, createdAt: Long, stream: String) {
        if (peerDeviceId.isBlank() || createdAt <= 0L) return
        val current = database.peerPullCursor(peerDeviceId, stream)
        if (createdAt > current) database.setPeerPullCursor(peerDeviceId, createdAt, stream)
    }

    private fun <T> encode(serializer: KSerializer<T>, value: T): String? =
        runCatching { json.encodeToString(serializer, value) }.getOrNull()

    private fun <T> decode(serializer: KSerializer<T>, payload: String): T? =
        runCatching { json.decodeFromString(serializer, payload) }.getOrNull()

    companion object {
        const val KIND_ITEM = "clipitem"
        const val KIND_BLOB = "clipblob"
        const val KIND_NOTIFICATION = "notifitem"
        const val KIND_CATCHUP = "clipcatchup"

        /** How often a replica says where it stopped, repairing lost frames. */
        const val CATCHUP_INTERVAL_MS = 15_000L

        /**
         * Raw bytes per frame: base64 adds a third and the hub caps a frame at
         * 256 KB, so 128 KB leaves room for the JSON envelope.
         */
        const val CHUNK_BYTES = 128 * 1024

        private const val MAX_FRAME_CHARS = 256 * 1024
        private const val MAX_MISSING_PER_ROUND = 24

        /** Items and chunks one catch-up round may carry; the rest waits. */
        private const val MAX_ITEMS_PER_ROUND = 4
        private const val MAX_CHUNKS_PER_ROUND = 120

        private const val PENDING_TTL_MS = 10 * 60 * 1000L

        /** How long a batch has to settle before the clipboard takes its last item. */
        private const val APPLY_SETTLE_MS = 1_200L

        /** A hub hiccup must not cost the frame. */
        private const val PUSH_ATTEMPTS = 3
        private const val PUSH_BACKOFF_MS = 250L

        private val SHA256 = Regex("^[0-9a-f]{64}$")
    }
}
