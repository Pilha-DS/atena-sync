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
 * Large payloads travel in bounded frames before the item frame. Progress is
 * persisted per transfer and per recipient: the receiver reports trusted byte
 * intervals, the sender skips confirmed intervals, and only a final verified
 * SHA-256 check produces a `VERIFIED` confirmation. The hub queue accepting a
 * frame is transport only; it is never treated as final delivery.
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
    private val metered: () -> Boolean = { false },
    /** Durable per-transfer state shared with ClipboardSync/BlobStore. */
    private val state: TransferStateStore = TransferStateStore(config.dataDir.resolve("transfer-state.json")),
    /** Test seam: replaces the hub push. Receives the same `.relay` target id. */
    private val frameSender: (suspend (toDeviceId: String, fromDeviceId: String, kind: String, payload: String) -> Boolean)? = null
) {
    private val log = LoggerFactory.getLogger(RelayClipboard::class.java)
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val staging: Path = config.dataDir.resolve("relay-incoming")

    /** One answer at a time: a slow push must not stack with the next request. */
    private val answering = java.util.concurrent.atomic.AtomicBoolean(false)

    /** Batching bookkeeping for progress acks; not used for trust. */
    private data class AckBatch(var bytes: Long = 0L, var chunks: Int = 0)
    private val ackBatches = java.util.concurrent.ConcurrentHashMap<String, AckBatch>()

    /** The pending "write this batch's last item to the clipboard" task. */
    @Volatile
    private var applyJob: Job? = null

    @Volatile
    private var job: Job? = null

    init {
        blobs.addReferenceProvider { state.protectedBlobIds() }
        runCatching {
            val complete = state.recoverIncoming(staging) { sha ->
                blobs.exists(sha) && blobs.verify(sha)
            }
            for (transfer in complete) {
                validateAndAckIncoming(
                    fromDeviceId = "",
                    sha = transfer.sha256,
                    transferId = transfer.transferId.ifBlank { transfer.sha256 },
                    total = transfer.total
                )
            }
        }.onFailure { log.debug("relay recovery failed: {}", it.message) }
    }

    fun start() {
        if (!config.clipboardEnabled && !config.notificationsEnabled) return
        if (job != null) return
        job = scope.launch(Dispatchers.IO) {
            while (isActive) {
                runCatching { pollOnce() }
                    .onFailure { log.debug("relay catch-up failed: {}", it.message) }
                delay(CATCHUP_INTERVAL_MS)
            }
        }
    }

    fun stop() {
        job?.cancel()
        job = null
        runCatching { state.flush() }
    }

    /** One reconciliation cycle; exposed for deterministic tests. */
    internal suspend fun pollOnce() {
        runCatching { catchUpAll() }
            .onFailure { log.debug("relay catch-up failed: {}", it.message) }
        retryPending()
        runCatching { queryPendingDeliveries() }
            .onFailure { log.debug("relay status query failed: {}", it.message) }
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

    private suspend fun pushItem(
        toDeviceId: String,
        item: ClipboardItemDto,
        budget: Budget? = null,
        skipBlobs: Set<String> = emptySet()
    ) {
        val ready = fitText(toDeviceId, item) ?: run {
            if (item.itemId.isNotBlank()) {
                state.recordOutgoingItemProgress(
                    toDeviceId, item.itemId, TransferDeliveryState.WAITING, "item cannot be framed"
                )
            }
            return
        }
        val payloadIds = payloadIds(ready)
        val delivery = state.ensureOutgoingItem(toDeviceId, ready.itemId, payloadIds)
        if (delivery.verified) return
        val body = encode(RelayClipItemFrame.serializer(), RelayClipItemFrame(item = ready)) ?: return
        if (!pushPayloads(toDeviceId, ready, budget, skipBlobs = skipBlobs)) {
            val exhausted = budget != null && budget.chunks <= 0
            state.recordOutgoingItemProgress(
                toDeviceId,
                ready.itemId,
                if (exhausted) TransferDeliveryState.TRANSFERRING else TransferDeliveryState.WAITING,
                if (exhausted) null else "payload transfer incomplete"
            )
            return
        }
        if (push(toDeviceId, KIND_ITEM, body)) {
            state.recordOutgoingItemProgress(toDeviceId, ready.itemId, TransferDeliveryState.TRANSFERRING)
        } else {
            state.recordOutgoingItemProgress(toDeviceId, ready.itemId, TransferDeliveryState.WAITING, "relay push failed")
        }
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

    /**
     * Sends only intervals the recipient has not durably confirmed. Confirmed
     * intervals come from durable `clipack`/catch-up state, never from an
     * in-memory offset or from the temporary file length.
     */
    private suspend fun pushPayloads(
        toDeviceId: String,
        item: ClipboardItemDto,
        budget: Budget? = null,
        requestedMissing: Map<String, List<ByteRange>> = emptyMap(),
        skipBlobs: Set<String> = emptySet()
    ): Boolean {
        if (item.skipped) return true
        val payloads = buildList {
            if (item.textRef.isNotBlank()) add(ClipboardBlobDto(blobId = item.textRef))
            addAll(item.fileBlobs())
        }
        for (blob in payloads) {
            val sha = blob.blobId
            if (sha.isBlank()) continue
            if (sha in skipBlobs) continue
            if (!SHA256.matches(sha)) {
                log.warn("relay: invalid blob id {} for {}", sha, item.itemId)
                return false
            }
            val path = blobs.path(sha) ?: run {
                log.debug("relay: payload {} of {} is gone", sha, item.itemId)
                return false
            }
            val total = Files.size(path)
            if (total <= 0L) continue
            if (total > config.clipboardMaxBytes) continue
            val existing = state.outgoing(toDeviceId, sha)
            if (existing?.verified == true) continue
            val record = state.ensureOutgoing(toDeviceId, sha, total, CHUNK_BYTES)
            if (record.verified) continue
            val explicit = requestedMissing[sha]
                ?.takeIf { record.total == total }
                ?.let { ByteRanges.normalize(it, total) }
            val rangesToSend = if (explicit != null) {
                explicit
            } else {
                ByteRanges.missing(record.confirmedRanges, total)
            }
            if (rangesToSend.isEmpty()) continue
            state.recordOutgoingProgress(toDeviceId, sha, TransferDeliveryState.TRANSFERRING)
            val transferId = record.transferId.ifBlank { sha }
            RandomAccessFile(path.toFile(), "r").use { raf ->
                val buffer = ByteArray(CHUNK_BYTES)
                for (range in rangesToSend) {
                    var offset = range.start
                    val end = range.endExclusive
                    raf.seek(offset)
                    while (offset < end) {
                        if (budget != null && budget.chunks <= 0) {
                            state.recordOutgoingProgress(toDeviceId, sha, TransferDeliveryState.TRANSFERRING)
                            log.debug("relay: chunk budget spent, {} resumes later", sha)
                            return false
                        }
                        val toRead = minOf(buffer.size.toLong(), end - offset).toInt()
                        val read = raf.read(buffer, 0, toRead)
                        if (read <= 0) break
                        val chunk = if (read == buffer.size) buffer else buffer.copyOf(read)
                        val frame = RelayClipBlobFrame(
                            blobId = sha,
                            offset = offset,
                            total = total,
                            data = Base64.getEncoder().encodeToString(chunk),
                            transferId = transferId,
                            chunkSize = CHUNK_BYTES,
                            protocol = TRANSFER_PROTOCOL_VERSION
                        )
                        val payload = encode(RelayClipBlobFrame.serializer(), frame) ?: return false
                        if (!push(toDeviceId, KIND_BLOB, payload)) {
                            state.markOutgoingFailed(toDeviceId, sha, "chunk push failed")
                            return false
                        }
                        budget?.let { it.chunks-- }
                        offset += read
                    }
                }
            }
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
            val delivered = runCatching {
                val direct = frameSender
                if (direct != null) {
                    direct(target, database.deviceId(), kind, payload)
                } else {
                    val client = hub()
                    if (client != null && client.reachable()) {
                        client.pushFrame(
                            toDeviceId = target,
                            fromDeviceId = database.deviceId(),
                            kind = kind,
                            payload = payload
                        )
                    } else {
                        false
                    }
                }
            }.onFailure { log.debug("relay: {} to {} failed: {}", kind, toDeviceId, it.message) }
                .getOrDefault(false)
            if (delivered) return true
            if (attempt < PUSH_ATTEMPTS - 1) delay(PUSH_BACKOFF_MS)
        }
        log.warn("relay: {} to {} not delivered after {} attempts", kind, toDeviceId, PUSH_ATTEMPTS)
        return false
    }

    // --- Receiving -------------------------------------------------------

    /**
     * Handles a frame addressed to this daemon's relay inbox.
     *
     * Returns true only when the frame is recognized and structurally valid /
     * accepted for processing. This is transport-level acceptance: it does NOT
     * mean the content hash was verified. Only the `VERIFIED` ack or catch-up
     * verification of the recipient produces final delivery confirmation.
     */
    fun handle(frame: RelayFrameDto): Boolean {
        return when (frame.kind) {
        KIND_BLOB -> onChunk(frame)
        KIND_ITEM -> onItem(frame)
        KIND_NOTIFICATION -> onNotification(frame)
        KIND_CATCHUP -> {
            val request = decode(RelayCatchUpFrame.serializer(), frame.payload) ?: return false
            if (answering.compareAndSet(false, true)) {
                scope.launch {
                    try {
                        onCatchUp(request, frame.fromDeviceId)
                    } catch (error: Exception) {
                        log.debug("relay catch-up answer failed: {}", error.message)
                    } finally {
                        answering.set(false)
                    }
                }
            }
            true
        }
        KIND_ACK -> onAck(frame)
        KIND_QUERY -> {
            val request = decode(RelayClipQueryFrame.serializer(), frame.payload) ?: return false
            val to = frame.fromDeviceId.ifBlank { request.requesterDeviceId }
            if (to.isBlank() || to == database.deviceId()) return false
            scope.launch {
                runCatching { onQuery(request, to) }
                    .onFailure { log.debug("relay query answer failed: {}", it.message) }
            }
            true
        }
        else -> false
        }
    }

    private fun onChunk(frame: RelayFrameDto): Boolean {
        val body = decode(RelayClipBlobFrame.serializer(), frame.payload) ?: return false
        val sha = body.blobId
        if (!SHA256.matches(sha)) return false
        if (body.total <= 0L || body.total > config.clipboardMaxBytes) return false
        val bytes = runCatching { Base64.getDecoder().decode(body.data) }.getOrNull() ?: return false
        if (bytes.isEmpty() || bytes.size > CHUNK_BYTES) return false
        if (body.offset < 0L || body.offset + bytes.size > body.total) return false
        val from = frame.fromDeviceId
        val chunkSize = if (body.chunkSize > 0) body.chunkSize else CHUNK_BYTES
        val transferId = body.transferId.ifBlank { sha }

        val existing = state.incoming(sha)
        if (existing != null && existing.total != body.total) return false
        if (existing?.verified == true) {
            if (blobs.exists(sha) && blobs.verify(sha)) {
                // Duplicate after a lost confirmation: re-ack without re-staging.
                sendBlobAck(from, sha, transferId, body.total, existing.receivedRanges, verified = true)
                return true
            }
            // Verified metadata but the blob vanished from disk: rebuild trust.
            state.resetIncoming(sha, "verified blob missing on disk")
        }

        val incoming = state.ensureIncoming(sha, body.total, chunkSize, transferId)
        val temp = staging.resolve(incoming.tempName.ifBlank { "$sha.part" })
        val written = runCatching {
            Files.createDirectories(staging)
            RandomAccessFile(temp.toFile(), "rw").use { raf ->
                raf.seek(body.offset)
                raf.write(bytes)
            }
            true
        }.onFailure { log.debug("relay: staging {} failed: {}", sha, it.message) }
            .getOrDefault(false)
        if (!written) return false

        val updated = state.recordIncomingChunk(
            sha256 = sha,
            total = body.total,
            chunkSize = chunkSize,
            start = body.offset,
            endExclusive = body.offset + bytes.size
        ) ?: return false

        if (state.isIncomingComplete(sha)) {
            ackBatches.remove(sha)
            return validateAndAckIncoming(from, sha, transferId, body.total)
        }

        val batch = ackBatches.computeIfAbsent(sha) { AckBatch() }
        batch.bytes += bytes.size
        batch.chunks++
        if (batch.chunks >= ACK_GROUP_CHUNKS || batch.bytes >= ACK_GROUP_BYTES) {
            if (state.flush()) {
                batch.bytes = 0L
                batch.chunks = 0
                sendBlobAck(
                    from, sha, transferId, body.total,
                    state.incomingRanges(sha), verified = false
                )
            } else {
                log.warn("relay: could not persist progress for {}; withholding progress ack", sha)
            }
        }
        return true
    }

    /**
     * Hash-verifies the staged file, moves it atomically into the blob store,
     * persists the VERIFIED record and only then sends the final confirmation.
     */
    private fun validateAndAckIncoming(
        fromDeviceId: String,
        sha: String,
        transferId: String,
        total: Long
    ): Boolean {
        val incoming = state.incoming(sha) ?: return false
        val temp = staging.resolve(incoming.tempName.ifBlank { "$sha.part" })
        val stored = runCatching {
            if (!Files.isRegularFile(temp)) error("staging file missing")
            blobs.putStream(Files.newInputStream(temp), sha).getOrThrow()
        }
        if (stored.isFailure) {
            runCatching { Files.deleteIfExists(temp) }
            state.resetIncoming(sha, stored.exceptionOrNull()?.message ?: "integrity check failed")
            ackBatches.remove(sha)
            log.warn("relay: payload {} failed verification, requesting again", sha)
            if (fromDeviceId.isNotBlank()) {
                sendBlobAck(
                    fromDeviceId, sha, transferId, total, emptyList(), verified = false,
                    status = RelayClipAckFrame.STATUS_FAILED,
                    error = stored.exceptionOrNull()?.message ?: "integrity check failed"
                )
            }
            return false
        }
        runCatching { Files.deleteIfExists(temp) }
        val recorded = state.markIncomingVerified(sha)
        if (!recorded) {
            log.warn("relay: validated {} but could not persist completion record", sha)
            if (fromDeviceId.isNotBlank()) {
                sendBlobAck(
                    fromDeviceId, sha, transferId, total,
                    state.incomingRanges(sha), verified = false,
                    error = "could not persist completion record"
                )
            }
            return false
        }
        ackBatches.remove(sha)
        log.debug("relay: payload {} verified and stored", sha)
        if (fromDeviceId.isNotBlank()) {
            sendBlobAck(fromDeviceId, sha, transferId, total, listOf(ByteRange(0L, total)), verified = true)
        }
        // The payload may be the one an item frame is waiting for.
        retryPending()
        return true
    }

    private fun sendBlobAck(
        toDeviceId: String,
        sha: String,
        transferId: String,
        total: Long,
        ranges: List<ByteRange>,
        verified: Boolean,
        status: String = if (verified) RelayClipAckFrame.STATUS_VERIFIED else RelayClipAckFrame.STATUS_RECEIVED,
        error: String? = null
    ) {
        if (toDeviceId.isBlank() || toDeviceId == database.deviceId()) return
        val ack = RelayClipAckFrame(
            destinationDeviceId = database.deviceId(),
            sourceDeviceId = toDeviceId,
            blobId = sha,
            sha256 = sha,
            size = total,
            transferId = transferId,
            protocol = TRANSFER_PROTOCOL_VERSION,
            status = status,
            receivedRanges = ranges,
            verifiedBlobs = if (verified) listOf(sha) else emptyList(),
            error = error,
            at = System.currentTimeMillis()
        )
        sendAck(toDeviceId, ack)
    }

    private fun sendItemAck(toDeviceId: String, item: ClipboardItemDto, payloadIds: List<String>) {
        if (toDeviceId.isBlank() || toDeviceId == database.deviceId()) return
        val verifiedPayloads = payloadIds.filter { it.isNotBlank() && blobs.exists(it) }
        val ack = RelayClipAckFrame(
            destinationDeviceId = database.deviceId(),
            sourceDeviceId = toDeviceId,
            itemId = item.itemId,
            status = RelayClipAckFrame.STATUS_VERIFIED,
            protocol = TRANSFER_PROTOCOL_VERSION,
            verifiedItems = listOf(item.itemId),
            verifiedBlobs = verifiedPayloads,
            at = System.currentTimeMillis()
        )
        sendAck(toDeviceId, ack)
    }

    private fun sendAck(toDeviceId: String, ack: RelayClipAckFrame) {
        val payload = encode(RelayClipAckFrame.serializer(), ack) ?: return
        scope.launch {
            runCatching { push(toDeviceId, KIND_ACK, payload) }
                .onFailure { log.debug("relay: ack to {} failed: {}", toDeviceId, it.message) }
        }
    }

    private fun onAck(frame: RelayFrameDto): Boolean {
        val ack = decode(RelayClipAckFrame.serializer(), frame.payload) ?: return false
        val own = database.deviceId()
        val target = ack.destinationDeviceId.ifBlank { frame.fromDeviceId }
        if (target.isBlank() || target == own) return false
        if (ack.destinationDeviceId.isNotBlank() &&
            frame.fromDeviceId.isNotBlank() &&
            ack.destinationDeviceId != frame.fromDeviceId
        ) return false
        return when (ack.status.uppercase()) {
            RelayClipAckFrame.STATUS_VERIFIED -> {
                var allPersisted = true
                val blobIds = linkedSetOf<String>()
                ack.verifiedBlobs.filter { SHA256.matches(it) }.forEach { blobIds += it }
                if (SHA256.matches(ack.sha256)) blobIds += ack.sha256
                if (SHA256.matches(ack.blobId)) blobIds += ack.blobId
                for (sha in blobIds) {
                    val outgoing = state.outgoing(target, sha) ?: continue
                    if (ack.size > 0L && outgoing.total > 0L && ack.size != outgoing.total) {
                        log.warn("relay: ack size mismatch for {} to {}", sha, target)
                        allPersisted = false
                        continue
                    }
                    if (!state.markOutgoingVerified(target, sha)) allPersisted = false
                }
                val itemIds = linkedSetOf<String>()
                itemIds += ack.verifiedItems
                if (ack.itemId.isNotBlank()) itemIds += ack.itemId
                for (itemId in itemIds) {
                    if (itemId.isBlank()) continue
                    if (!state.markOutgoingItemVerified(target, itemId, blobIds.toList())) {
                        allPersisted = false
                    }
                }
                if (blobIds.isEmpty() && itemIds.none { it.isNotBlank() }) return false
                allPersisted
            }
            RelayClipAckFrame.STATUS_RECEIVED -> {
                val sha = ack.sha256.ifBlank { ack.blobId }
                if (!SHA256.matches(sha)) return false
                if (ack.size > 0L) {
                    val outgoing = state.outgoing(target, sha)
                    if (outgoing != null && outgoing.total > 0L && ack.size != outgoing.total) return false
                }
                val outgoing = state.outgoing(target, sha) ?: return true
                if (outgoing.verified) return true
                state.recordOutgoingConfirmed(target, sha, ack.receivedRanges) != null
            }
            RelayClipAckFrame.STATUS_FAILED -> {
                val sha = ack.sha256.ifBlank { ack.blobId }
                if (SHA256.matches(sha)) {
                    state.markOutgoingFailed(target, sha, ack.error ?: "recipient rejected content")
                }
                if (ack.itemId.isNotBlank()) {
                    state.recordOutgoingItemProgress(
                        target, ack.itemId, TransferDeliveryState.WAITING,
                        ack.error ?: "recipient rejected item"
                    )
                }
                true
            }
            else -> false
        }
    }

    private suspend fun onQuery(request: RelayClipQueryFrame, toDeviceId: String) {
        if (toDeviceId.isBlank() || toDeviceId == database.deviceId()) return
        val verifiedBlobs = linkedSetOf<String>()
        val verifiedItems = linkedSetOf<String>()
        val candidates = (request.blobIds + request.transferIds)
            .filter { SHA256.matches(it) }
            .distinct()
            .take(MAX_QUERY_IDS)
        for (sha in candidates) {
            if (isLocallyValidated(sha)) verifiedBlobs += sha
        }
        for (itemId in request.itemIds.filter { it.isNotBlank() }.distinct().take(MAX_QUERY_IDS)) {
            val item = clipboard.findItem(itemId) ?: continue
            val payloads = payloadIds(item)
            if (payloads.all { blobs.exists(it) }) {
                verifiedItems += itemId
                payloads.filter { it.isNotBlank() && blobs.exists(it) }.forEach { verifiedBlobs += it }
            }
        }
        if (verifiedBlobs.isEmpty() && verifiedItems.isEmpty()) return
        val ack = RelayClipAckFrame(
            destinationDeviceId = database.deviceId(),
            sourceDeviceId = toDeviceId,
            status = RelayClipAckFrame.STATUS_VERIFIED,
            protocol = TRANSFER_PROTOCOL_VERSION,
            verifiedBlobs = verifiedBlobs.toList(),
            verifiedItems = verifiedItems.toList(),
            at = System.currentTimeMillis()
        )
        sendAck(toDeviceId, ack)
    }

    /** A recipient query/confirmation must prove the content hash on disk. */
    private fun isLocallyValidated(sha: String): Boolean {
        if (!blobs.exists(sha) || !blobs.verify(sha)) return false
        val existing = state.incoming(sha)
        return if (existing != null) {
            existing.verified || state.markIncomingVerified(sha)
        } else {
            state.noteIncomingValidated(sha, blobs.size(sha), CHUNK_BYTES)
        }
    }

    private fun onItem(frame: RelayFrameDto): Boolean {
        val body = decode(RelayClipItemFrame.serializer(), frame.payload) ?: return false
        val item = body.item
        if (item.itemId.isBlank()) return false
        if (item.originDeviceId == database.deviceId()) return true
        runCatching { advanceCursor(frame.fromDeviceId, item.createdAt, SyncStreams.CLIPBOARD_RELAY) }
            .onFailure { log.debug("relay: cursor update failed: {}", it.message) }
        if (!payloadsReady(item)) {
            // The payload frames come first, so a missing one means a lost
            // frame. Hold the item durably and ask for the payload next round.
            state.putPendingItem(item, fromDeviceId = frame.fromDeviceId)
            log.debug("relay: item {} waits for its payload", item.itemId)
            return true
        }
        val payloads = payloadIds(item)
        if (!apply(item)) {
            state.putPendingItem(item, fromDeviceId = frame.fromDeviceId)
            return false
        }
        state.removePendingItem(item.itemId)
        sendItemAck(frame.fromDeviceId, item, payloads)
        return true
    }

    private fun onNotification(frame: RelayFrameDto): Boolean {
        // The phone is send-only: it publishes its own popups and keeps no
        // remote history, so a pushed one is simply not stored.
        if (!config.notificationsAutoApply) return true
        val body = decode(RelayNotifFrame.serializer(), frame.payload) ?: return false
        val item = body.item
        if (item.originDeviceId == database.deviceId()) return true
        advanceCursor(frame.fromDeviceId, item.createdAt, SyncStreams.NOTIFICATION_RELAY)
        val recorded = notifications.publish(item).item
        if (!recorded.applied && config.notificationsAutoApply &&
            notifications.isNewestRemote(recorded.itemId, database.deviceId())
        ) {
            val applied = notificationApplier?.applyRemote(recorded) ?: false
            if (applied) notifications.markApplied(recorded.itemId)
        }
        return true
    }

    private fun apply(rawItem: ClipboardItemDto): Boolean = runCatching {
        val item = resolveText(rawItem)
        state.removePendingItem(item.itemId)
        val response = clipboard.publish(item)
        if (!response.stored && response.reason != "duplicate") return@runCatching false
        val recorded = response.item
        if (recorded.applied || !config.clipboardAutoApply) return@runCatching true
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
        true
    }.onFailure { log.warn("relay: applying item {} failed: {}", rawItem.itemId, it.message) }.getOrDefault(false)

    /** Retries the items whose payload arrived after the item frame. */
    private fun retryPending() {
        val now = System.currentTimeMillis()
        for (pending in state.pendingItems()) {
            if (!payloadsReady(pending.item)) continue
            val payloads = payloadIds(pending.item)
            if (apply(pending.item)) {
                state.removePendingItem(pending.item.itemId)
                if (pending.fromDeviceId.isNotBlank()) {
                    sendItemAck(pending.fromDeviceId, pending.item, payloads)
                }
            }
        }
        val expired = state.prunePendingItems(now, PENDING_TTL_MS)
        expired.forEach { log.warn("relay: item {} dropped, payload never arrived", it) }
    }

    /**
     * The peer asked what it is missing. Its item list and interval report are
     * the authority: items it already holds are not sent again, and only the
     * missing intervals of a payload are retransmitted.
     */
    private suspend fun onCatchUp(request: RelayCatchUpFrame, to: String) {
        if (to.isBlank() || to == database.deviceId()) return
        val budget = Budget(MAX_CHUNKS_PER_ROUND)

        for (sha in request.verifiedBlobs.filter { SHA256.matches(it) }.take(MAX_CONFIRM_PER_ROUND)) {
            var outgoing = state.outgoing(to, sha)
            if (outgoing == null) {
                // The recipient already validated this content (previous
                // transfer, direct lane or another device). Record that
                // knowledge so we never retransmit it later.
                val path = blobs.path(sha) ?: continue
                outgoing = state.ensureOutgoing(to, sha, Files.size(path), CHUNK_BYTES)
            }
            if (outgoing.verified) continue
            state.markOutgoingVerified(to, sha)
        }
        for (itemId in request.verifiedItems.filter { it.isNotBlank() }.take(MAX_CONFIRM_PER_ROUND)) {
            val delivery = state.outgoingItem(to, itemId)
            if (delivery == null) {
                val localItem = clipboard.findItem(itemId) ?: continue
                val ids = payloadIds(localItem)
                state.ensureOutgoingItem(to, itemId, ids)
                state.markOutgoingItemVerified(to, itemId, ids)
                continue
            }
            if (delivery.verified) continue
            state.markOutgoingItemVerified(to, itemId, delivery.blobIds)
        }

        val missingBySha = request.missingTransfers
            .filter { SHA256.matches(it.sha256) && it.total > 0L }
            .associateBy { it.sha256 }
        val requestedShas = linkedSetOf<String>()
        requestedShas += request.missingBlobs.filter { SHA256.matches(it) }
        requestedShas += missingBySha.keys

        val sentThisRound = linkedSetOf<String>()
        for (sha in requestedShas.take(MAX_MISSING_PER_ROUND)) {
            val outgoing = state.outgoing(to, sha)
            if (outgoing?.verified == true) continue
            val info = missingBySha[sha]
            val path = blobs.path(sha) ?: run {
                log.debug("relay: requested payload {} is gone locally", sha)
                if (outgoing != null) state.markOutgoingFailed(to, sha, "source blob missing")
                continue
            }
            val actualTotal = Files.size(path)
            val total = info?.total?.takeIf { it == actualTotal } ?: actualTotal
            if (total <= 0L || total > config.clipboardMaxBytes) continue
            val record = outgoing ?: state.ensureOutgoing(to, sha, total, CHUNK_BYTES)
            if (record.verified) continue
            val ranges: List<ByteRange>
            if (info != null && info.total == actualTotal) {
                val missing = ByteRanges.normalize(info.missingRanges, total)
                val received = ByteRanges.missing(missing, total)
                state.setOutgoingConfirmedRanges(to, sha, received)
                if (missing.isEmpty()) continue
                ranges = missing
            } else {
                // Legacy receiver (or divergence): it did not report trusted
                // intervals, so the whole content is requested again.
                state.resetOutgoingConfirmed(to, sha)
                ranges = listOf(ByteRange(0L, total))
            }
            val carrier = ClipboardItemDto(blobs = listOf(ClipboardBlobDto(blobId = sha)))
            val pushed = pushPayloads(to, carrier, budget, requestedMissing = mapOf(sha to ranges))
            if (pushed) sentThisRound += sha
            if (budget.chunks <= 0) break
        }

        if (config.clipboardEnabled) {
            val known = request.haveItemIds.toHashSet()
            val pendingItems = clipboard.listSince(0L, config.clipboardHistory).items
                .filter { it.originDeviceId != to && it.itemId.isNotBlank() && it.itemId !in known }
                .filter { state.outgoingItem(to, it.itemId)?.verified != true }
                .sortedBy { it.createdAt }
                .take(MAX_ITEMS_PER_ROUND)
            for (item in pendingItems) {
                if (budget.chunks <= 0) break
                // Payload intervals already sent in this catch-up must not be
                // sent again before the recipient's ack has been processed.
                pushItem(to, item, budget, skipBlobs = sentThisRound)
            }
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
        val client = hub()
        if (frameSender == null && (client == null || !client.reachable())) return
        val targets = targets()
        if (targets.isEmpty()) return
        val own = database.deviceId()
        val missing = linkedSetOf<String>()
        for (pending in state.pendingItems()) {
            for (blobId in payloadIds(pending.item)) {
                if (blobId.isNotBlank() && !blobs.exists(blobId)) missing += blobId
            }
        }
        for (transfer in state.allIncoming()) {
            if (!transfer.verified) continue
            val temp = staging.resolve(transfer.tempName.ifBlank { "${transfer.sha256}.part" })
            runCatching { Files.deleteIfExists(temp) }
        }
        val incomplete = state.allIncoming().filter { !it.verified }
        val missingTransfers = ArrayList<RelayMissingTransfer>()
        for (transfer in incomplete) {
            // If the content arrived complete through the direct lane while
            // the relay had a partial staging file, trust the validated blob
            // and stop requesting relay intervals for it.
            if (blobs.exists(transfer.sha256) && blobs.verify(transfer.sha256)) {
                state.markIncomingVerified(transfer.sha256)
                val temp = staging.resolve(transfer.tempName.ifBlank { "${transfer.sha256}.part" })
                runCatching { Files.deleteIfExists(temp) }
                continue
            }
            val missingRanges = ByteRanges.missing(transfer.receivedRanges, transfer.total)
            if (missingRanges.isEmpty()) continue
            missing += transfer.sha256
            if (missingTransfers.size < MAX_MISSING_PER_ROUND) {
                missingTransfers += RelayMissingTransfer(
                    transferId = transfer.transferId.ifBlank { transfer.sha256 },
                    sha256 = transfer.sha256,
                    total = transfer.total,
                    chunkSize = transfer.chunkSize,
                    missingRanges = missingRanges
                )
            }
        }
        val haveItems = clipboard.listSince(0L, config.clipboardHistory).items
            .filter { it.originDeviceId != own }
            .map { it.itemId }
            .filter { it.isNotBlank() }
        val haveNotes = notifications.listSince(0L, config.notificationsHistory).items
            .filter { it.originDeviceId != own }
            .map { it.itemId }
            .filter { it.isNotBlank() }
        val verifiedBlobs = locallyVerifiedBlobIds().toList().take(MAX_VERIFIED_PER_CATCHUP)
        for (target in targets) {
            val request = RelayCatchUpFrame(
                sinceClipboard = database.peerPullCursor(target, SyncStreams.CLIPBOARD_RELAY),
                sinceNotifications = database.peerPullCursor(target, SyncStreams.NOTIFICATION_RELAY),
                missingBlobs = missing.toList().take(MAX_MISSING_PER_ROUND),
                haveItemIds = haveItems,
                haveNotificationIds = haveNotes,
                protocol = TRANSFER_PROTOCOL_VERSION,
                verifiedBlobs = verifiedBlobs,
                verifiedItems = haveItems,
                missingTransfers = missingTransfers
            )
            val payload = encode(RelayCatchUpFrame.serializer(), request) ?: continue
            push(target, KIND_CATCHUP, payload)
        }
    }

    /** Asks recipients about content whose final confirmation may have been lost. */
    internal suspend fun queryPendingDeliveries() {
        if (metered()) return
        val client = hub()
        if (frameSender == null && (client == null || !client.reachable())) return
        val own = database.deviceId()
        val outgoingByTarget = state.allOutgoing()
            .filter { !it.verified && it.targetDeviceId.isNotBlank() && it.targetDeviceId != own && it.state != TransferDeliveryState.PENDING }
            .groupBy { it.targetDeviceId }
        val itemsByTarget = state.allOutgoingItems()
            .filter { !it.verified && it.targetDeviceId.isNotBlank() && it.targetDeviceId != own && it.state != TransferDeliveryState.PENDING }
            .groupBy { it.targetDeviceId }
        for (target in (outgoingByTarget.keys + itemsByTarget.keys).distinct()) {
            val transfers = outgoingByTarget[target].orEmpty()
            val items = itemsByTarget[target].orEmpty()
            val query = RelayClipQueryFrame(
                requesterDeviceId = own,
                transferIds = transfers.map { it.transferId.ifBlank { it.sha256 } }.filter { SHA256.matches(it) }
                    .distinct().take(MAX_QUERY_IDS),
                blobIds = transfers.map { it.sha256 }.filter { SHA256.matches(it) }
                    .distinct().take(MAX_QUERY_IDS),
                itemIds = items.map { it.itemId }.filter { it.isNotBlank() }
                    .distinct().take(MAX_QUERY_IDS)
            )
            if (query.transferIds.isEmpty() && query.blobIds.isEmpty() && query.itemIds.isEmpty()) continue
            val payload = encode(RelayClipQueryFrame.serializer(), query) ?: continue
            push(target, KIND_QUERY, payload)
        }
    }

    private fun locallyVerifiedBlobIds(): Set<String> {
        val result = linkedSetOf<String>()
        result += state.verifiedIncomingBlobs()
        result += state.verifiedBlobsFor(database.deviceId())
        for (item in clipboard.listSince(0L, config.clipboardHistory).items) {
            for (blobId in payloadIds(item)) {
                if (blobId.isNotBlank() && SHA256.matches(blobId) && blobs.exists(blobId)) result += blobId
            }
        }
        return result
    }

    private fun payloadIds(item: ClipboardItemDto): List<String> = buildList {
        if (item.textRef.isNotBlank()) add(item.textRef)
        item.fileBlobs().forEach { if (it.blobId.isNotBlank()) add(it.blobId) }
    }.distinct()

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
        const val KIND_ACK = "clipack"
        const val KIND_QUERY = "clipquery"

        /** How often a replica says where it stopped, repairing lost frames. */
        const val CATCHUP_INTERVAL_MS = 15_000L

        /**
         * Raw bytes per frame: base64 adds a third and the hub caps a frame at
         * 256 KB, so 128 KB leaves room for the JSON envelope.
         */
        const val CHUNK_BYTES = 128 * 1024

        /** Receiver acknowledges persisted progress in groups, not per chunk. */
        private const val ACK_GROUP_CHUNKS = 4
        private const val ACK_GROUP_BYTES = 512 * 1024L

        private const val MAX_FRAME_CHARS = 256 * 1024
        private const val MAX_MISSING_PER_ROUND = 24
        private const val MAX_CONFIRM_PER_ROUND = 128
        private const val MAX_VERIFIED_PER_CATCHUP = 256
        private const val MAX_QUERY_IDS = 64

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
