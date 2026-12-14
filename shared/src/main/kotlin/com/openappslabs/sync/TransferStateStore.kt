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

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.slf4j.LoggerFactory
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption

/** Protocol version carried by the transfer frames. Older peers ignore the field. */
const val TRANSFER_PROTOCOL_VERSION = 2

/** Delivery lifecycle of one content transfer towards one recipient. */
@Serializable
enum class TransferDeliveryState {
    PENDING,
    TRANSFERRING,
    RECEIVED,
    VERIFIED,
    FAILED,
    WAITING
}

/**
 * Half-open byte interval `[start, endExclusive)`.
 *
 * Intervals are always stored normalized: sorted, non-overlapping and with
 * adjacent ranges merged. A file's temporary length is never used as a
 * substitute for this set.
 */
@Serializable
data class ByteRange(
    val start: Long = 0L,
    val endExclusive: Long = 0L
) {
    val length: Long get() = (endExclusive - start).coerceAtLeast(0L)
}

object ByteRanges {

    fun normalize(ranges: List<ByteRange>, total: Long): List<ByteRange> {
        if (total <= 0L) return emptyList()
        val sorted = ranges
            .mapNotNull { range ->
                val start = range.start.coerceIn(0L, total)
                val end = range.endExclusive.coerceIn(start, total)
                if (end > start) ByteRange(start, end) else null
            }
            .sortedBy { it.start }
        if (sorted.isEmpty()) return emptyList()
        val merged = ArrayList<ByteRange>(sorted.size)
        var current = sorted.first()
        for (next in sorted.drop(1)) {
            current = if (next.start <= current.endExclusive) {
                ByteRange(current.start, maxOf(current.endExclusive, next.endExclusive))
            } else {
                merged += current
                next
            }
        }
        merged += current
        return merged
    }

    fun add(current: List<ByteRange>, start: Long, endExclusive: Long, total: Long): List<ByteRange> =
        normalize(current + ByteRange(start, endExclusive), total)

    fun missing(received: List<ByteRange>, total: Long): List<ByteRange> {
        if (total <= 0L) return emptyList()
        val normalized = normalize(received, total)
        val result = ArrayList<ByteRange>()
        var cursor = 0L
        for (range in normalized) {
            if (range.start > cursor) result += ByteRange(cursor, range.start)
            cursor = maxOf(cursor, range.endExclusive)
            if (cursor >= total) break
        }
        if (cursor < total) result += ByteRange(cursor, total)
        return result
    }

    fun covers(ranges: List<ByteRange>, total: Long): Boolean {
        if (total <= 0L) return false
        val normalized = normalize(ranges, total)
        return normalized.size == 1 &&
            normalized[0].start == 0L &&
            normalized[0].endExclusive >= total
    }

    fun clampToLength(ranges: List<ByteRange>, length: Long): List<ByteRange> {
        if (length <= 0L) return emptyList()
        return normalize(ranges, Long.MAX_VALUE).mapNotNull { range ->
            val end = minOf(range.endExclusive, length)
            if (range.start < end) ByteRange(range.start, end) else null
        }
    }

    fun totalBytes(ranges: List<ByteRange>): Long =
        normalize(ranges, Long.MAX_VALUE).sumOf { it.length }
}

/** Sender-side state for one content id towards one recipient device. */
@Serializable
data class OutgoingTransfer(
    val transferId: String = "",
    val sha256: String = "",
    val targetDeviceId: String = "",
    val total: Long = 0L,
    val chunkSize: Int = 0,
    val protocol: Int = TRANSFER_PROTOCOL_VERSION,
    val state: TransferDeliveryState = TransferDeliveryState.PENDING,
    val confirmedRanges: List<ByteRange> = emptyList(),
    val queuedAt: Long = 0L,
    val updatedAt: Long = 0L,
    val verifiedAt: Long = 0L,
    val attempts: Int = 0,
    val lastError: String? = null
) {
    val confirmedBytes: Long get() = ByteRanges.totalBytes(confirmedRanges)
    val verified: Boolean get() = state == TransferDeliveryState.VERIFIED
}

/** Sender-side item delivery state, also per recipient. */
@Serializable
data class OutgoingItemDelivery(
    val itemId: String = "",
    val targetDeviceId: String = "",
    val state: TransferDeliveryState = TransferDeliveryState.PENDING,
    val blobIds: List<String> = emptyList(),
    val queuedAt: Long = 0L,
    val updatedAt: Long = 0L,
    val verifiedAt: Long = 0L,
    val attempts: Int = 0,
    val lastError: String? = null
) {
    val verified: Boolean get() = state == TransferDeliveryState.VERIFIED
}

/** Receiver-side durable progress for one content id. */
@Serializable
data class IncomingTransfer(
    val transferId: String = "",
    val sha256: String = "",
    val total: Long = 0L,
    val chunkSize: Int = 0,
    val protocol: Int = TRANSFER_PROTOCOL_VERSION,
    val state: TransferDeliveryState = TransferDeliveryState.PENDING,
    val receivedRanges: List<ByteRange> = emptyList(),
    val tempName: String = "",
    val attempts: Int = 0,
    val createdAt: Long = 0L,
    val updatedAt: Long = 0L,
    val verifiedAt: Long = 0L,
    val lastError: String? = null
) {
    val receivedBytes: Long get() = ByteRanges.totalBytes(receivedRanges)
    val verified: Boolean get() = state == TransferDeliveryState.VERIFIED
}

@Serializable
data class PendingRelayItem(
    val item: ClipboardItemDto = ClipboardItemDto(),
    val since: Long = 0L,
    /** Peer that sent the item frame; needed to acknowledge after payloads arrive. */
    val fromDeviceId: String = ""
)

/** A direct-lane clipboard item whose blob failed repeatedly; kept for recovery. */
@Serializable
data class FailedClipboardItem(
    val peerDeviceId: String = "",
    val item: ClipboardItemDto = ClipboardItemDto(),
    val attempts: Int = 0,
    val failedAt: Long = 0L,
    val nextRetryAt: Long = 0L,
    val lastError: String? = null
)

/**
 * Durable state for chunked clipboard/file transfers, per-target delivery and
 * failed clipboard recovery. Kept in one atomically-written JSON file so a
 * daemon/app restart can rebuild progress from metadata instead of trusting
 * temporary file sizes or in-memory offsets.
 */
class TransferStateStore(
    private val file: Path,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val persistBatch: Int = 8,
    private val persistIntervalMs: Long = 500L,
    /** Test seam: when this returns true every durable write fails. */
    private val failWrites: () -> Boolean = { false }
) {
    private val log = LoggerFactory.getLogger(TransferStateStore::class.java)
    private val lock = Any()
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = true
        prettyPrint = true
    }

    private val outgoing = linkedMapOf<String, OutgoingTransfer>()
    private val outgoingItems = linkedMapOf<String, OutgoingItemDelivery>()
    private val incoming = linkedMapOf<String, IncomingTransfer>()
    private val pendingItems = linkedMapOf<String, PendingRelayItem>()
    private val failedItems = linkedMapOf<String, FailedClipboardItem>()

    private var dirty = false
    private var batchedMutations = 0
    private var lastPersistAt = 0L

    init {
        runCatching {
            Files.createDirectories(file.toAbsolutePath().parent)
            if (Files.isRegularFile(file)) {
                val decoded = json.decodeFromString(StateFile.serializer(), String(Files.readAllBytes(file), Charsets.UTF_8))
                decoded.outgoing.forEach { outgoing[outgoingKey(it.targetDeviceId, it.sha256)] = it }
                decoded.outgoingItems.forEach { outgoingItems[itemKey(it.targetDeviceId, it.itemId)] = it }
                decoded.incoming.forEach { incoming[it.sha256] = it }
                decoded.pendingItems.forEach { pendingItems[it.item.itemId] = it }
                decoded.failedItems.forEach {
                    failedItems[failedKey(it.peerDeviceId, it.item.itemId)] = it
                }
            }
        }.onFailure { log.warn("unreadable transfer state at {}: {}", file, it.message) }
        lastPersistAt = clock()
    }

    // --- Sender state ----------------------------------------------------

    fun outgoing(targetDeviceId: String, sha256: String): OutgoingTransfer? =
        synchronized(lock) { outgoing[outgoingKey(targetDeviceId, sha256)] }

    fun outgoingForTarget(targetDeviceId: String): List<OutgoingTransfer> = synchronized(lock) {
        outgoing.values.filter { it.targetDeviceId == targetDeviceId }
    }

    fun outgoingForSha(sha256: String): List<OutgoingTransfer> = synchronized(lock) {
        outgoing.values.filter { it.sha256 == sha256 }
    }

    fun allOutgoing(): List<OutgoingTransfer> = synchronized(lock) { outgoing.values.toList() }

    fun verifiedBlobsFor(targetDeviceId: String): Set<String> = synchronized(lock) {
        outgoing.values
            .filter { it.targetDeviceId == targetDeviceId && it.verified }
            .map { it.sha256 }
            .toSet()
    }

    fun ensureOutgoing(
        targetDeviceId: String,
        sha256: String,
        total: Long,
        chunkSize: Int,
        transferId: String = sha256,
        now: Long = clock()
    ): OutgoingTransfer = synchronized(lock) {
        val key = outgoingKey(targetDeviceId, sha256)
        val existing = outgoing[key]
        if (existing != null) {
            if (existing.total == total && existing.chunkSize == chunkSize) return@synchronized existing
            // Same content id always has the same size; a mismatch is invalid
            // metadata and must not overwrite a verified record.
            return@synchronized existing
        }
        val record = OutgoingTransfer(
            transferId = transferId.ifBlank { sha256 },
            sha256 = sha256,
            targetDeviceId = targetDeviceId,
            total = total,
            chunkSize = chunkSize,
            protocol = TRANSFER_PROTOCOL_VERSION,
            state = TransferDeliveryState.PENDING,
            queuedAt = now,
            updatedAt = now
        )
        outgoing[key] = record
        markDirty()
        persistLocked(force = true)
        record
    }

    fun recordOutgoingProgress(
        targetDeviceId: String,
        sha256: String,
        state: TransferDeliveryState = TransferDeliveryState.TRANSFERRING,
        now: Long = clock()
    ): OutgoingTransfer? = synchronized(lock) {
        val key = outgoingKey(targetDeviceId, sha256)
        val current = outgoing[key] ?: return@synchronized null
        if (current.verified || current.state == TransferDeliveryState.VERIFIED) return@synchronized current
        val updated = current.copy(state = state, updatedAt = now)
        outgoing[key] = updated
        markDirty()
        maybePersistLocked()
        updated
    }

    /** Recipient reported these intervals durably stored; merge into confirmed set. */
    fun recordOutgoingConfirmed(
        targetDeviceId: String,
        sha256: String,
        ranges: List<ByteRange>,
        now: Long = clock()
    ): OutgoingTransfer? = synchronized(lock) {
        val key = outgoingKey(targetDeviceId, sha256)
        val current = outgoing[key] ?: return@synchronized null
        if (current.verified) return@synchronized current
        val merged = ByteRanges.normalize(current.confirmedRanges + ranges, current.total.takeIf { it > 0L } ?: Long.MAX_VALUE)
        val state = when {
            current.state == TransferDeliveryState.PENDING -> TransferDeliveryState.TRANSFERRING
            current.state == TransferDeliveryState.WAITING || current.state == TransferDeliveryState.FAILED ->
                TransferDeliveryState.TRANSFERRING
            else -> current.state
        }
        val updated = current.copy(
            state = state,
            confirmedRanges = merged,
            lastError = null,
            updatedAt = now
        )
        val wasDirty = dirty
        val prevBatch = batchedMutations
        val prevLast = lastPersistAt
        outgoing[key] = updated
        markDirty()
        if (!persistLocked(force = true)) {
            outgoing[key] = current
            dirty = wasDirty
            batchedMutations = prevBatch
            lastPersistAt = prevLast
            return@synchronized null
        }
        updated
    }

    fun markOutgoingFailed(
        targetDeviceId: String,
        sha256: String,
        reason: String,
        retryable: Boolean = true,
        now: Long = clock()
    ): OutgoingTransfer? = synchronized(lock) {
        val key = outgoingKey(targetDeviceId, sha256)
        val current = outgoing[key] ?: return@synchronized null
        if (current.verified) return@synchronized current
        val updated = current.copy(
            state = if (retryable) TransferDeliveryState.WAITING else TransferDeliveryState.FAILED,
            attempts = current.attempts + 1,
            lastError = reason,
            updatedAt = now
        )
        outgoing[key] = updated
        markDirty()
        maybePersistLocked()
        updated
    }

    /**
     * Recipient confirmed full content hash. The transition is persisted
     * atomically; if the write fails the record is rolled back to its previous
     * state so the caller never observes a false VERIFIED confirmation.
     */
    fun markOutgoingVerified(
        targetDeviceId: String,
        sha256: String,
        total: Long = 0L,
        chunkSize: Int = 0,
        now: Long = clock()
    ): Boolean = synchronized(lock) {
        val key = outgoingKey(targetDeviceId, sha256)
        val current = outgoing[key]
        if (current?.verified == true) return@synchronized true
        val base = current ?: OutgoingTransfer(
            transferId = sha256,
            sha256 = sha256,
            targetDeviceId = targetDeviceId,
            total = total,
            chunkSize = chunkSize,
            protocol = TRANSFER_PROTOCOL_VERSION,
            queuedAt = now
        )
        val effectiveTotal = when {
            base.total > 0L -> base.total
            total > 0L -> total
            else -> base.confirmedRanges.maxOfOrNull { it.endExclusive } ?: 0L
        }
        val full = if (effectiveTotal > 0L) listOf(ByteRange(0L, effectiveTotal)) else base.confirmedRanges
        val wasDirty = dirty
        val prevBatch = batchedMutations
        val prevLast = lastPersistAt
        outgoing[key] = base.copy(
            state = TransferDeliveryState.VERIFIED,
            confirmedRanges = ByteRanges.normalize(base.confirmedRanges + full, effectiveTotal.takeIf { it > 0L } ?: Long.MAX_VALUE),
            verifiedAt = if (base.verifiedAt > 0L) base.verifiedAt else now,
            updatedAt = now,
            lastError = null
        )
        markDirty()
        val persisted = persistLocked(force = true)
        if (!persisted) {
            if (current == null) outgoing.remove(key) else outgoing[key] = current
            dirty = wasDirty
            batchedMutations = prevBatch
            lastPersistAt = prevLast
            return@synchronized false
        }
        true
    }


    /** Receiver is authoritative about intervals it still lacks. */
    fun setOutgoingConfirmedRanges(
        targetDeviceId: String,
        sha256: String,
        ranges: List<ByteRange>,
        now: Long = clock()
    ): OutgoingTransfer? = synchronized(lock) {
        val key = outgoingKey(targetDeviceId, sha256)
        val current = outgoing[key] ?: return@synchronized null
        if (current.verified) return@synchronized current
        val total = current.total.takeIf { it > 0L } ?: return@synchronized current
        val updated = current.copy(
            state = TransferDeliveryState.TRANSFERRING,
            confirmedRanges = ByteRanges.normalize(ranges, total),
            updatedAt = now,
            lastError = null
        )
        val wasDirty = dirty
        val prevBatch = batchedMutations
        val prevLast = lastPersistAt
        outgoing[key] = updated
        markDirty()
        if (!persistLocked(force = true)) {
            outgoing[key] = current
            dirty = wasDirty
            batchedMutations = prevBatch
            lastPersistAt = prevLast
            return@synchronized null
        }
        updated
    }

    /**
     * The recipient explicitly reported missing intervals for content this
     * sender had marked VERIFIED (for example its local file was removed or
     * corrupted). Reopen the transfer from the intervals it actually holds.
     */
    fun reopenOutgoing(
        targetDeviceId: String,
        sha256: String,
        receivedRanges: List<ByteRange>,
        now: Long = clock()
    ): OutgoingTransfer? = synchronized(lock) {
        val key = outgoingKey(targetDeviceId, sha256)
        val current = outgoing[key] ?: return@synchronized null
        val total = current.total.takeIf { it > 0L } ?: return@synchronized null
        val updated = current.copy(
            state = TransferDeliveryState.TRANSFERRING,
            confirmedRanges = ByteRanges.normalize(receivedRanges, total),
            verifiedAt = 0L,
            updatedAt = now,
            lastError = null
        )
        val wasDirty = dirty
        val prevBatch = batchedMutations
        val prevLast = lastPersistAt
        outgoing[key] = updated
        markDirty()
        if (!persistLocked(force = true)) {
            outgoing[key] = current
            dirty = wasDirty
            batchedMutations = prevBatch
            lastPersistAt = prevLast
            return@synchronized null
        }
        updated
    }

    fun resetOutgoingConfirmed(
        targetDeviceId: String,
        sha256: String,
        now: Long = clock()
    ): OutgoingTransfer? = setOutgoingConfirmedRanges(targetDeviceId, sha256, emptyList(), now)

    /** Marks an incoming record as recorded by content even if it arrived by direct LAN. */
    fun noteIncomingValidated(
        sha256: String,
        total: Long,
        chunkSize: Int = 0,
        now: Long = clock()
    ): Boolean = synchronized(lock) {
        if (!SHA256_PATTERN.matches(sha256) || total <= 0L) return@synchronized false
        if (incoming[sha256]?.verified == true) return@synchronized true
        ensureIncoming(sha256, total, chunkSize, now = now)
        markIncomingVerified(sha256, now)
    }

    // --- Outgoing items ---------------------------------------------------

    fun outgoingItem(targetDeviceId: String, itemId: String): OutgoingItemDelivery? =
        synchronized(lock) { outgoingItems[itemKey(targetDeviceId, itemId)] }

    fun ensureOutgoingItem(
        targetDeviceId: String,
        itemId: String,
        blobIds: List<String>,
        now: Long = clock()
    ): OutgoingItemDelivery = synchronized(lock) {
        val key = itemKey(targetDeviceId, itemId)
        val existing = outgoingItems[key]
        if (existing != null) {
            if (existing.blobIds.toSet() == blobIds.toSet()) return@synchronized existing
            val updated = existing.copy(blobIds = blobIds.distinct(), updatedAt = now)
            outgoingItems[key] = updated
            markDirty()
            maybePersistLocked()
            return@synchronized updated
        }
        val record = OutgoingItemDelivery(
            itemId = itemId,
            targetDeviceId = targetDeviceId,
            state = TransferDeliveryState.PENDING,
            blobIds = blobIds.distinct(),
            queuedAt = now,
            updatedAt = now
        )
        outgoingItems[key] = record
        markDirty()
        persistLocked(force = true)
        record
    }

    fun recordOutgoingItemProgress(
        targetDeviceId: String,
        itemId: String,
        state: TransferDeliveryState,
        reason: String? = null,
        now: Long = clock()
    ): OutgoingItemDelivery? = synchronized(lock) {
        val key = itemKey(targetDeviceId, itemId)
        val current = outgoingItems[key] ?: return@synchronized null
        if (current.verified) return@synchronized current
        val updated = current.copy(
            state = state,
            lastError = reason,
            attempts = if (state == TransferDeliveryState.WAITING || state == TransferDeliveryState.FAILED) {
                current.attempts + 1
            } else current.attempts,
            updatedAt = now
        )
        outgoingItems[key] = updated
        markDirty()
        maybePersistLocked()
        updated
    }

    /**
     * Atomically marks an item and its already-known payload records VERIFIED
     * for one recipient. Rollback on persistence failure.
     */
    fun markOutgoingItemVerified(
        targetDeviceId: String,
        itemId: String,
        blobIds: List<String> = emptyList(),
        now: Long = clock()
    ): Boolean = synchronized(lock) {
        val key = itemKey(targetDeviceId, itemId)
        val current = outgoingItems[key]
        if (current?.verified == true) return@synchronized true
        val cleanBlobIds = blobIds.filter { it.isNotBlank() }.distinct()
        val previousBlobs = LinkedHashMap<String, OutgoingTransfer>()
        for (blobId in cleanBlobIds) {
            val bKey = outgoingKey(targetDeviceId, blobId)
            outgoing[bKey]?.let { previousBlobs[bKey] = it }
        }
        val wasDirty = dirty
        val prevBatch = batchedMutations
        val prevLast = lastPersistAt
        outgoingItems[key] = (current ?: OutgoingItemDelivery(
            itemId = itemId,
            targetDeviceId = targetDeviceId,
            blobIds = cleanBlobIds,
            queuedAt = now
        )).copy(
            state = TransferDeliveryState.VERIFIED,
            blobIds = (current?.blobIds.orEmpty() + cleanBlobIds).filter { it.isNotBlank() }.distinct(),
            verifiedAt = current?.verifiedAt?.takeIf { it > 0L } ?: now,
            updatedAt = now,
            lastError = null
        )
        for (blobId in cleanBlobIds) {
            val bKey = outgoingKey(targetDeviceId, blobId)
            val blob = outgoing[bKey] ?: continue
            outgoing[bKey] = blob.copy(
                state = TransferDeliveryState.VERIFIED,
                confirmedRanges = if (blob.total > 0L) listOf(ByteRange(0L, blob.total)) else blob.confirmedRanges,
                verifiedAt = blob.verifiedAt.takeIf { it > 0L } ?: now,
                updatedAt = now,
                lastError = null
            )
        }
        markDirty()
        val persisted = persistLocked(force = true)
        if (!persisted) {
            if (current == null) outgoingItems.remove(key) else outgoingItems[key] = current
            for (blobId in cleanBlobIds) {
                val bKey = outgoingKey(targetDeviceId, blobId)
                val previous = previousBlobs[bKey]
                if (previous == null) outgoing.remove(bKey) else outgoing[bKey] = previous
            }
            dirty = wasDirty
            batchedMutations = prevBatch
            lastPersistAt = prevLast
            return@synchronized false
        }
        true
    }

    fun allOutgoingItems(): List<OutgoingItemDelivery> =
        synchronized(lock) { outgoingItems.values.toList() }

    // --- Receiver state ---------------------------------------------------

    fun incoming(sha256: String): IncomingTransfer? = synchronized(lock) { incoming[sha256] }

    fun allIncoming(): List<IncomingTransfer> = synchronized(lock) { incoming.values.toList() }

    fun ensureIncoming(
        sha256: String,
        total: Long,
        chunkSize: Int,
        transferId: String = sha256,
        now: Long = clock()
    ): IncomingTransfer = synchronized(lock) {
        val existing = incoming[sha256]
        if (existing != null && existing.total == total) {
            if (existing.tempName.isNotBlank()) return@synchronized existing
            val fixed = existing.copy(tempName = tempNameFor(sha256), updatedAt = now)
            incoming[sha256] = fixed
            markDirty()
            maybePersistLocked()
            return@synchronized fixed
        }
        // Never rewrite a verified record from conflicting metadata.
        if (existing != null && existing.verified) return@synchronized existing
        val record = IncomingTransfer(
            transferId = transferId.ifBlank { sha256 },
            sha256 = sha256,
            total = total,
            chunkSize = chunkSize,
            protocol = TRANSFER_PROTOCOL_VERSION,
            state = TransferDeliveryState.PENDING,
            receivedRanges = emptyList(),
            tempName = tempNameFor(sha256),
            createdAt = now,
            updatedAt = now
        )
        incoming[sha256] = record
        markDirty()
        persistLocked(force = true)
        record
    }

    /** Records a written chunk interval. Progress writes can be batched. */
    fun recordIncomingChunk(
        sha256: String,
        total: Long,
        chunkSize: Int,
        start: Long,
        endExclusive: Long,
        now: Long = clock()
    ): IncomingTransfer? = synchronized(lock) {
        if (total <= 0L || start < 0L || endExclusive <= start || endExclusive > total) return@synchronized null
        if (!SHA256_PATTERN.matches(sha256)) return@synchronized null
        val current = incoming[sha256] ?: ensureIncoming(sha256, total, chunkSize, now = now)
        if (current.total != total) return@synchronized null
        if (current.verified) return@synchronized current
        val ranges = ByteRanges.add(current.receivedRanges, start, endExclusive, total)
        val updated = current.copy(
            state = if (ByteRanges.covers(ranges, total)) {
                TransferDeliveryState.RECEIVED
            } else {
                TransferDeliveryState.TRANSFERRING
            },
            receivedRanges = ranges,
            updatedAt = now,
            lastError = null
        )
        incoming[sha256] = updated
        markDirty()
        maybePersistLocked()
        updated
    }

    fun missingIncomingRanges(sha256: String): List<ByteRange> = synchronized(lock) {
        val current = incoming[sha256] ?: return@synchronized emptyList()
        if (current.verified) return@synchronized emptyList()
        ByteRanges.missing(current.receivedRanges, current.total)
    }

    fun incomingRanges(sha256: String): List<ByteRange> = synchronized(lock) {
        incoming[sha256]?.receivedRanges.orEmpty()
    }

    fun isIncomingComplete(sha256: String): Boolean = synchronized(lock) {
        val current = incoming[sha256] ?: return@synchronized false
        current.verified || ByteRanges.covers(current.receivedRanges, current.total)
    }

    fun markIncomingVerified(sha256: String, now: Long = clock()): Boolean = synchronized(lock) {
        val current = incoming[sha256] ?: return@synchronized false
        if (current.verified) return@synchronized true
        val wasDirty = dirty
        val prevBatch = batchedMutations
        val prevLast = lastPersistAt
        incoming[sha256] = current.copy(
            state = TransferDeliveryState.VERIFIED,
            receivedRanges = listOf(ByteRange(0L, current.total)),
            verifiedAt = now,
            updatedAt = now,
            lastError = null
        )
        markDirty()
        val persisted = persistLocked(force = true)
        if (!persisted) {
            incoming[sha256] = current
            dirty = wasDirty
            batchedMutations = prevBatch
            lastPersistAt = prevLast
            return@synchronized false
        }
        true
    }

    /** Corrupt staging: forget trusted intervals but keep the record for re-fetch. */
    fun resetIncoming(sha256: String, reason: String, now: Long = clock()): IncomingTransfer? =
        synchronized(lock) {
            val current = incoming[sha256] ?: return@synchronized null
            val updated = current.copy(
                state = TransferDeliveryState.TRANSFERRING,
                receivedRanges = emptyList(),
                verifiedAt = 0L,
                attempts = current.attempts + 1,
                lastError = reason,
                updatedAt = now
            )
            incoming[sha256] = updated
            markDirty()
            // The invalidated ranges must never be trusted again, even when
            // the write fails: keep the sanitized state dirty for retry.
            persistLocked(force = true)
            updated
        }

    /** Forgets an unneeded incoming record (for example an expired transfer). */
    fun forgetIncoming(sha256: String): Boolean = synchronized(lock) {
        val current = incoming[sha256] ?: return@synchronized true
        val wasDirty = dirty
        val prevBatch = batchedMutations
        val prevLast = lastPersistAt
        incoming.remove(sha256)
        markDirty()
        if (!persistLocked(force = true)) {
            incoming[sha256] = current
            dirty = wasDirty
            batchedMutations = prevBatch
            lastPersistAt = prevLast
            return@synchronized false
        }
        true
    }

    fun verifiedIncomingBlobs(): Set<String> = synchronized(lock) {
        incoming.values.filter { it.verified }.map { it.sha256 }.toSet()
    }

    /**
     * Rebuilds trusted progress from durable metadata and temporary files.
     * Temporary file length only trims intervals; it never adds trust.
     */
    fun recoverIncoming(staging: Path, blobVerified: (String) -> Boolean): List<IncomingTransfer> =
        synchronized(lock) {
            for ((sha, current) in incoming.toList()) {
                if (current.verified) continue
                if (blobVerified(sha)) {
                    // The blob store already holds hash-validated bytes. Only
                    // promote to VERIFIED when that fact becomes durable.
                    val previous = current
                    val wasDirty = dirty
                    val prevBatch = batchedMutations
                    val prevLast = lastPersistAt
                    val now = clock()
                    incoming[sha] = current.copy(
                        state = TransferDeliveryState.VERIFIED,
                        receivedRanges = listOf(ByteRange(0L, current.total)),
                        verifiedAt = now,
                        updatedAt = now,
                        lastError = null
                    )
                    markDirty()
                    if (!persistLocked(force = true)) {
                        incoming[sha] = previous
                        dirty = wasDirty
                        batchedMutations = prevBatch
                        lastPersistAt = prevLast
                    }
                    continue
                }
                val name = current.tempName.ifBlank { tempNameFor(sha) }
                val temp = staging.resolve(name)
                val length = runCatching { if (Files.isRegularFile(temp)) Files.size(temp) else -1L }
                    .getOrDefault(-1L)
                val ranges = if (length <= 0L) emptyList() else ByteRanges.clampToLength(current.receivedRanges, length)
                val state = when {
                    ranges.isEmpty() -> TransferDeliveryState.PENDING
                    ByteRanges.covers(ranges, current.total) -> TransferDeliveryState.RECEIVED
                    else -> TransferDeliveryState.TRANSFERRING
                }
                val fixed = current.copy(
                    tempName = name,
                    receivedRanges = ranges,
                    state = state,
                    updatedAt = clock()
                )
                if (fixed != current) {
                    incoming[sha] = fixed
                    markDirty()
                    // Keep the sanitized intervals even if this write fails;
                    // the durable file is never trusted over the real disk.
                    persistLocked(force = true)
                }
            }
            incoming.values.filter { !it.verified && ByteRanges.covers(it.receivedRanges, it.total) }
        }

    // --- Pending relay items ---------------------------------------------

    fun pendingItems(): List<PendingRelayItem> = synchronized(lock) { pendingItems.values.toList() }

    fun pendingItem(itemId: String): PendingRelayItem? = synchronized(lock) { pendingItems[itemId] }

    fun putPendingItem(item: ClipboardItemDto, since: Long = clock(), fromDeviceId: String = "") {
        synchronized(lock) {
            val previous = pendingItems[item.itemId]
            pendingItems[item.itemId] = PendingRelayItem(
                item = item,
                since = previous?.since?.takeIf { it > 0L } ?: since,
                fromDeviceId = fromDeviceId.ifBlank { previous?.fromDeviceId.orEmpty() }
            )
            markDirty()
            persistLocked(force = true)
        }
    }

    fun removePendingItem(itemId: String) {
        synchronized(lock) {
            if (pendingItems.remove(itemId) != null) {
                markDirty()
                persistLocked(force = true)
            }
        }
    }

    /** Drops pending items older than TTL; returns the dropped item ids. */
    fun prunePendingItems(now: Long = clock(), ttlMs: Long): List<String> = synchronized(lock) {
        val expired = pendingItems.entries.filter { now - it.value.since > ttlMs }.map { it.key }
        if (expired.isEmpty()) return@synchronized emptyList()
        expired.forEach { pendingItems.remove(it) }
        markDirty()
        persistLocked(force = true)
        expired
    }

    // --- Failed clipboard recovery ---------------------------------------

    fun failedItems(peerDeviceId: String? = null): List<FailedClipboardItem> = synchronized(lock) {
        failedItems.values.filter { peerDeviceId == null || it.peerDeviceId == peerDeviceId }
            .sortedBy { it.failedAt }
    }

    fun recordFailedItem(
        peerDeviceId: String,
        item: ClipboardItemDto,
        attempts: Int,
        error: String,
        now: Long = clock()
    ): FailedClipboardItem? = synchronized(lock) {
        val key = failedKey(peerDeviceId, item.itemId)
        val existing = failedItems[key]
        val record = FailedClipboardItem(
            peerDeviceId = peerDeviceId,
            item = item,
            attempts = maxOf(attempts, existing?.attempts ?: 0),
            failedAt = existing?.failedAt?.takeIf { it > 0L } ?: now,
            nextRetryAt = now + failureBackoffMs(maxOf(attempts, 1)),
            lastError = error
        )
        val wasDirty = dirty
        val prevBatch = batchedMutations
        val prevLast = lastPersistAt
        failedItems[key] = record
        markDirty()
        if (!persistLocked(force = true)) {
            if (existing == null) failedItems.remove(key) else failedItems[key] = existing
            dirty = wasDirty
            batchedMutations = prevBatch
            lastPersistAt = prevLast
            return@synchronized null
        }
        record
    }

    fun removeFailedItem(peerDeviceId: String, itemId: String) {
        synchronized(lock) {
            if (failedItems.remove(failedKey(peerDeviceId, itemId)) != null) {
                markDirty()
                persistLocked(force = true)
            }
        }
    }

    fun pruneFailedItems(now: Long = clock(), retentionMs: Long): Int = synchronized(lock) {
        val before = failedItems.size
        failedItems.entries.removeIf { now - it.value.failedAt > retentionMs }
        val removed = before - failedItems.size
        if (removed > 0) {
            markDirty()
            persistLocked(force = true)
        }
        removed
    }

    // --- Retention and cleanup -------------------------------------------

    /**
     * Explicit expiry policy for persisted transfers. Stalled transfers are
     * forgotten after [staleMs]; verified completion records are retained for
     * [verifiedRetentionMs] and then dropped so `transfer-state.json` cannot
     * grow without bound. Staging files of dropped incoming transfers are
     * removed only after the state write succeeds.
     */
    fun pruneTransfers(
        staging: Path? = null,
        now: Long = clock(),
        staleMs: Long = DEFAULT_STALE_TRANSFER_MS,
        verifiedRetentionMs: Long = DEFAULT_VERIFIED_RETENTION_MS
    ): Int = synchronized(lock) {
        val outSnapshot = LinkedHashMap(outgoing)
        val itemSnapshot = LinkedHashMap(outgoingItems)
        val inSnapshot = LinkedHashMap(incoming)
        val wasDirty = dirty
        val prevBatch = batchedMutations
        val prevLast = lastPersistAt
        val temps = ArrayList<Path>()
        var removed = 0

        val expiredOutgoing = outgoing.filterValues { record ->
            if (record.verified) {
                expired(record.updatedAt.takeIf { it > 0L } ?: record.verifiedAt, now, verifiedRetentionMs)
            } else {
                expired(record.updatedAt.takeIf { it > 0L } ?: record.queuedAt, now, staleMs)
            }
        }.keys
        for (key in expiredOutgoing) {
            outgoing.remove(key)
            removed++
        }
        val expiredItems = outgoingItems.filterValues { delivery ->
            if (delivery.verified) {
                expired(delivery.updatedAt.takeIf { it > 0L } ?: delivery.verifiedAt, now, verifiedRetentionMs)
            } else {
                expired(delivery.updatedAt.takeIf { it > 0L } ?: delivery.queuedAt, now, staleMs)
            }
        }.keys
        for (key in expiredItems) {
            outgoingItems.remove(key)
            removed++
        }
        val expiredIncoming = incoming.filterValues { transfer ->
            if (transfer.verified) {
                expired(transfer.updatedAt.takeIf { it > 0L } ?: transfer.verifiedAt, now, verifiedRetentionMs)
            } else {
                expired(transfer.updatedAt.takeIf { it > 0L } ?: transfer.createdAt, now, staleMs)
            }
        }
        for ((sha, transfer) in expiredIncoming) {
            incoming.remove(sha)
            staging?.let { dir ->
                temps.add(dir.resolve(transfer.tempName.ifBlank { tempNameFor(sha) }))
            }
            removed++
        }
        if (removed == 0) return@synchronized 0
        markDirty()
        if (!persistLocked(force = true)) {
            outgoing.clear(); outgoing.putAll(outSnapshot)
            outgoingItems.clear(); outgoingItems.putAll(itemSnapshot)
            incoming.clear(); incoming.putAll(inSnapshot)
            dirty = wasDirty
            batchedMutations = prevBatch
            lastPersistAt = prevLast
            return@synchronized 0
        }
        for (temp in temps) runCatching { Files.deleteIfExists(temp) }
        removed
    }

    private fun expired(timestamp: Long, now: Long, ttlMs: Long): Boolean =
        timestamp > 0L && ttlMs >= 0L && now - timestamp > ttlMs

    // --- Garbage collection protection -----------------------------------

    /**
     * Blob ids that must survive automatic cleanup because a pending item,
     * an unverified outgoing transfer, or a recoverable failure still needs
     * them. Local clipboard history protection is added by the caller.
     */
    fun protectedBlobIds(): Set<String> = synchronized(lock) {
        val protected = linkedSetOf<String>()
        for (record in outgoing.values) {
            if (!record.verified) protected += record.sha256
        }
        for (delivery in outgoingItems.values) {
            if (!delivery.verified) protected += delivery.blobIds
        }
        for (transfer in incoming.values) {
            if (!transfer.verified) protected += transfer.sha256
        }
        for (pending in pendingItems.values) {
            pending.item.textRef.takeIf { it.isNotBlank() }?.let { protected += it }
            pending.item.fileBlobs().forEach { if (it.blobId.isNotBlank()) protected += it.blobId }
        }
        for (failed in failedItems.values) {
            failed.item.textRef.takeIf { it.isNotBlank() }?.let { protected += it }
            failed.item.fileBlobs().forEach { if (it.blobId.isNotBlank()) protected += it.blobId }
        }
        protected
    }

    // --- Persistence ------------------------------------------------------

    /** Forces a synchronous flush of batched progress. */
    fun flush(): Boolean = synchronized(lock) { persistLocked(force = true) }

    fun close() {
        runCatching { flush() }
    }

    private fun markDirty() {
        dirty = true
        batchedMutations++
    }

    private fun maybePersistLocked() {
        val now = clock()
        if (batchedMutations >= persistBatch || now - lastPersistAt >= persistIntervalMs) {
            persistLocked(force = true)
        }
    }

    /** Writes the state file atomically. Returns false on any write failure. */
    private fun persistLocked(force: Boolean): Boolean {
        if (!force && !dirty) return true
        if (failWrites()) {
            log.warn("could not write transfer state at {}: injected write failure", file)
            return false
        }
        var tmp: Path? = null
        return try {
            val parent = file.toAbsolutePath().parent
            Files.createDirectories(parent)
            tmp = Files.createTempFile(parent, ".transfer-state-", ".part")
            val payload = StateFile(
                outgoing = outgoing.values.toList(),
                outgoingItems = outgoingItems.values.toList(),
                incoming = incoming.values.toList(),
                pendingItems = pendingItems.values.toList(),
                failedItems = failedItems.values.toList()
            )
            val bytes = json.encodeToString(StateFile.serializer(), payload).toByteArray(Charsets.UTF_8)
            FileChannel.open(tmp, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING).use { channel ->
                val buffer = ByteBuffer.wrap(bytes)
                while (buffer.hasRemaining()) channel.write(buffer)
                channel.force(true)
            }
            Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            dirty = false
            batchedMutations = 0
            lastPersistAt = clock()
            true
        } catch (error: Exception) {
            runCatching { tmp?.let { Files.deleteIfExists(it) } }
            log.warn("could not write transfer state at {}: {}", file, error.message)
            false
        }
    }

    private fun outgoingKey(target: String, sha: String) = "$target|$sha"
    private fun itemKey(target: String, itemId: String) = "$target|$itemId"
    private fun failedKey(peer: String, itemId: String) = "$peer|$itemId"
    private fun tempNameFor(sha: String) = "$sha.part"

    private fun failureBackoffMs(attempts: Int): Long {
        val base = 30_000L
        val cap = 10 * 60 * 1000L
        var delay = base
        repeat((attempts - 1).coerceIn(0, 6)) {
            delay = (delay * 2).coerceAtMost(cap)
        }
        return delay.coerceAtMost(cap)
    }

    @Serializable
    private data class StateFile(
        val version: Int = 1,
        val outgoing: List<OutgoingTransfer> = emptyList(),
        val outgoingItems: List<OutgoingItemDelivery> = emptyList(),
        val incoming: List<IncomingTransfer> = emptyList(),
        val pendingItems: List<PendingRelayItem> = emptyList(),
        val failedItems: List<FailedClipboardItem> = emptyList()
    )

    companion object {
        private val SHA256_PATTERN = Regex("^[0-9a-f]{64}$")
        const val DEFAULT_FAILED_RETENTION_MS = 7L * 24 * 60 * 60 * 1000

        /** Unfinished transfers untouched for this long are abandoned. */
        const val DEFAULT_STALE_TRANSFER_MS = 7L * 24 * 60 * 60 * 1000

        /** Completion metadata kept for history/reconciliation before pruning. */
        const val DEFAULT_VERIFIED_RETENTION_MS = 30L * 24 * 60 * 60 * 1000
    }
}
