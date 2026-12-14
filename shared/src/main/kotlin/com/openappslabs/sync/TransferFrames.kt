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

/**
 * Receiver -> sender confirmation (`clipack`).
 *
 * [destinationDeviceId] identifies the recipient that produced the confirmation,
 * [blobId]/[sha256] the content, and [protocol] the transfer protocol version.
 * Only `VERIFIED` means the full content was written, its SHA-256 matched the
 * expected id, the validated blob was persisted and the record was flushed.
 */
@Serializable
data class RelayClipAckFrame(
    val destinationDeviceId: String = "",
    val sourceDeviceId: String = "",
    val itemId: String = "",
    val blobId: String = "",
    val sha256: String = "",
    val size: Long = 0L,
    val transferId: String = "",
    val protocol: Int = 1,
    val status: String = STATUS_RECEIVED,
    val receivedRanges: List<ByteRange> = emptyList(),
    val verifiedBlobs: List<String> = emptyList(),
    val verifiedItems: List<String> = emptyList(),
    val error: String? = null,
    val at: Long = 0L
) {
    companion object {
        const val STATUS_RECEIVED = "RECEIVED"
        const val STATUS_VERIFIED = "VERIFIED"
        const val STATUS_FAILED = "FAILED"
    }
}

/** Sender asks the recipient whether it already validated content whose ack was lost. */
@Serializable
data class RelayClipQueryFrame(
    val requesterDeviceId: String = "",
    val transferIds: List<String> = emptyList(),
    val blobIds: List<String> = emptyList(),
    val itemIds: List<String> = emptyList(),
    /** Transfer protocol version; old frames decode as 1. */
    val protocol: Int = 1
)

/**
 * Missing intervals reported by a receiver in catch-up. The sender resends only
 * these ranges instead of the whole file.
 */
@Serializable
data class RelayMissingTransfer(
    val transferId: String = "",
    val sha256: String = "",
    val total: Long = 0L,
    val chunkSize: Int = 0,
    val missingRanges: List<ByteRange> = emptyList()
)
