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

import com.openappslabs.sync.runtime.ModuleStatusDto

import com.openappslabs.atena.sdk.selection.MethodWeights
import com.openappslabs.atena.sdk.selection.StabilityConfig
import com.openappslabs.atena.sdk.selection.TransportPlan
import com.openappslabs.atena.sdk.selection.TransportSwitch
import com.openappslabs.atena.sdk.selection.TransportWeights
import kotlinx.serialization.Serializable

@Serializable
data class NoteDto(
    val uuid: String = "",
    val title: String = "",
    val content: String = "",
    val category: String = "",
    val createdTime: Long = 0L,
    val updatedTime: Long = 0L,
    val isPinned: Boolean = false,
    val isLocked: Boolean = false,
    val isTrashed: Boolean = false,
    val openInEditMode: Boolean? = null,
    val isEncrypted: Boolean = false,
    val encryptionSalt: String? = null,
    val encryptedContent: String? = null,
    val format: String = "text"
)

@Serializable
data class DeletionDto(
    val uuid: String = "",
    val deletedAt: Long = 0L
)

@Serializable
data class SyncRequest(
    val cursor: Long = 0L,
    val deviceId: String = "",
    val deviceName: String = "",
    val notes: List<NoteDto> = emptyList(),
    val deletions: List<DeletionDto> = emptyList(),
    val categories: List<String> = emptyList()
)

@Serializable
data class SyncResponse(
    val cursor: Long = 0L,
    val serverTime: Long = 0L,
    val notes: List<NoteDto> = emptyList(),
    val deletions: List<DeletionDto> = emptyList(),
    val categories: List<String> = emptyList()
)

@Serializable
data class PingResponse(
    val status: String = "ok",
    val serverTime: Long = 0L,
    val version: String = BuildInfo.VERSION,
    val role: String = "atena-sync"
)

@Serializable
data class ErrorResponse(val error: String)

@Serializable
data class HealthResponse(
    val status: String = "ok",
    val name: String = BuildInfo.NAME,
    val version: String = BuildInfo.VERSION,
    val loopbackPort: Int = DEFAULT_LOOPBACK_PORT,
    val lanPort: Int = DEFAULT_LAN_PORT,
    val deviceId: String = "",
    val deviceName: String = "",
    val peers: Int = 0,
    val hubConfigured: Boolean = false
)

@Serializable
data class SetupResponse(
    val token: String,
    val loopbackUrl: String,
    val deviceId: String,
    val deviceName: String
)

/**
 * One direction of a link, from the local daemon's point of view.
 * [latencyMs] null means "never measured"; [ok] means the last attempt worked.
 */
@Serializable
data class DirectionDto(
    val ok: Boolean = false,
    val latencyMs: Long? = null,
    val bytes: Long = 0L,
    val items: Long = 0L,
    val failures: Int = 0,
    val lastAt: Long = 0L,
    /** Smoothed goodput for this direction, in bytes/s. */
    val bytesPerSec: Double = 0.0
)

/** `outbound` = local → peer (id goes out); `inbound` = peer → local. */
@Serializable
data class DirectionsDto(
    val outbound: DirectionDto = DirectionDto(),
    val inbound: DirectionDto = DirectionDto()
)

@Serializable
data class LinkDto(
    val id: String,
    val kind: String,
    val available: Boolean,
    val latencyMs: Long? = null,
    val stability: Double = 1.0,
    val cost: Int = 0,
    val batteryImpact: Int = 0,
    val label: String = "",
    val score: Double = 0.0,
    /** Scored lane this link belongs to (`p2p_lan`, `hub`, …). */
    val method: String? = null,
    val peerDeviceId: String? = null,
    val directions: DirectionsDto? = null
)

/**
 * Round-trip reachability check. The receiver is asked to call us back so both
 * directions are proven, which a one-way ping cannot do behind asymmetric
 * firewalls.
 */
@Serializable
data class ProbeRequest(
    val fromDeviceId: String = "",
    val fromDeviceName: String = "",
    val fromHost: String = "",
    val fromPort: Int = 0,
    val reverse: Boolean = true,
    val at: Long = 0L
)

@Serializable
data class ProbeResponse(
    val ok: Boolean = true,
    val deviceId: String = "",
    val deviceName: String = "",
    val serverTime: Long = 0L,
    val reverseOk: Boolean = false,
    val reverseLatencyMs: Long = 0L
)

/**
 * Credentials for the daemon-hosted private AP. `psk` is derived from the
 * pairing token, so the paired peer can join without typing it.
 */
@Serializable
data class ApInfoResponse(
    val implemented: Boolean = false,
    val active: Boolean = false,
    /** `host` when we created the AP, `client` when we joined a peer's. */
    val role: String = "none",
    val ssid: String = "",
    val psk: String = "",
    val hidden: Boolean = true,
    val host: String = "",
    val port: Int = 0,
    val channel: Int = 0,
    val reason: String = "",
    /** `atena-sync://join?...` with token + credentials — treat as a password. */
    val link: String = ""
)

/** Joining the AP the other device hosts (phone hotspot or PC AP). */
@Serializable
data class ApJoinRequest(
    val ssid: String = "",
    val psk: String = ""
)

@Serializable
data class LinksResponse(
    val links: List<LinkDto> = emptyList(),
    val preferred: String? = null
)

@Serializable
data class PeerDto(
    val deviceId: String,
    val deviceName: String,
    val host: String,
    val port: Int,
    val lastSeenAt: Long = 0L,
    val latencyMs: Long? = null,
    val paired: Boolean = false
)

@Serializable
data class PeersResponse(val peers: List<PeerDto> = emptyList())

@Serializable
data class HubConfigRequest(
    val url: String = "",
    val token: String = ""
)

@Serializable
data class HubConfigResponse(
    val url: String = "",
    val configured: Boolean = false
)

@Serializable
data class TransportDto(
    val id: String,
    val enabled: Boolean = false,
    val available: Boolean = false,
    val reason: String = "",
    val implemented: Boolean = true,
    /** `hub_*` lanes only serve the legacy streams; the universal path never uses them. */
    val legacy: Boolean = false,
    /** First taxonomy level: `lan`, `ap`, `internet`, `wifi_direct`, `bluetooth`. */
    val medium: String = "",
    /** Second taxonomy level inside the medium: `p2p`, `client_server`, `hub`. */
    val role: String = "",
    val mediumLabel: String = "",
    val roleLabel: String = "",
    /** Combined label, e.g. `LAN · Cliente/Servidor`. */
    val label: String = ""
)

@Serializable
data class TransportsResponse(
    val transports: List<TransportDto> = emptyList(),
    val network: String = "unknown",
    /** The ten scored lanes, with the reason each one is blocked. */
    val methods: List<TransportMethodDto> = emptyList(),
    /** Lane the selector currently prefers for the hub/loopback set. */
    val selected: String? = null
)

/** One row of the ten-method table, scored for diagnostics. */
@Serializable
data class TransportMethodDto(
    val method: String,
    val enabled: Boolean = false,
    val eligible: Boolean = false,
    val score: Double? = null,
    val reason: String = "",
    val implemented: Boolean = true,
    val medium: String = "",
    val role: String = "",
    val mediumLabel: String = "",
    val roleLabel: String = "",
    val label: String = ""
)

@Serializable
data class TransportsUpdateRequest(
    val lan: Boolean? = null,
    val sync_p2p_lan: Boolean? = null,
    val ap_host: Boolean? = null,
    val ap_join: Boolean? = null,
    val sync_p2p_ap: Boolean? = null,
    val hub_wifi: Boolean? = null,
    val hub_cellular: Boolean? = null,
    val p2p_remote: Boolean? = null,
    val wifi_direct: Boolean? = null,
    val bluetooth: Boolean? = null
)

/** Partial update of the scoring table; every field is optional. */
@Serializable
data class TransportWeightsUpdateRequest(
    val methods: Map<String, MethodWeights>? = null,
    val stability: StabilityConfig? = null,
    val metricTtlMs: Long? = null,
    val fastThresholdBytesPerSec: Long? = null
)

@Serializable
data class TransportWeightsResponse(
    val weights: TransportWeights = TransportWeights(),
    val serverTime: Long = 0L
)

@Serializable
data class TransportPlansResponse(
    val plans: List<TransportPlan> = emptyList(),
    val network: String = "unknown"
)

@Serializable
data class TransportHistoryResponse(
    /** `deviceId` → switches, oldest first. */
    val switches: Map<String, List<TransportSwitch>> = emptyMap()
)

/**
 * Heavy content that could not leave yet. `opId` is content-addressed, so the
 * same snapshot queued twice stays one row and the peer can dedupe on send.
 */
data class PendingTransferRow(
    val opId: String,
    val target: String,
    val appId: String,
    val atenaId: String,
    val contract: String,
    val payload: String,
    val updatedAt: Long,
    val originDeviceId: String,
    val sizeBytes: Long,
    val kind: String = "snapshot",
    val reason: String = "",
    val attempts: Int = 0,
    val createdAt: Long = 0L
)

@Serializable
data class PendingTransferDto(
    val opId: String = "",
    val target: String = "",
    val appId: String = "",
    val atenaId: String = "",
    val sizeBytes: Long = 0L,
    val kind: String = "snapshot",
    val reason: String = "",
    val attempts: Int = 0,
    val createdAt: Long = 0L
)

@Serializable
data class PendingTransfersResponse(
    val transfers: List<PendingTransferDto> = emptyList(),
    /** False while the current interface is metered/cellular. */
    val heavyAllowed: Boolean = true
)

@Serializable
data class AgendaEventDto(
    val uuid: String = "",
    val title: String = "",
    val description: String = "",
    val location: String = "",
    val startTime: Long = 0L,
    val endTime: Long = 0L,
    val allDay: Boolean = false,
    val color: String = "",
    val createdTime: Long = 0L,
    val updatedTime: Long = 0L
)

@Serializable
data class AgendaDeletionDto(
    val uuid: String = "",
    val deletedAt: Long = 0L
)

@Serializable
data class AgendaSyncRequest(
    val cursor: Long = 0L,
    val deviceId: String = "",
    val deviceName: String = "",
    val events: List<AgendaEventDto> = emptyList(),
    val deletions: List<AgendaDeletionDto> = emptyList()
)

@Serializable
data class AgendaSyncResponse(
    val cursor: Long = 0L,
    val serverTime: Long = 0L,
    val events: List<AgendaEventDto> = emptyList(),
    val deletions: List<AgendaDeletionDto> = emptyList()
)

@Serializable
data class AgendaTimerDto(
    val uuid: String = "",
    val title: String = "",
    val endTime: Long = 0L,
    val createdTime: Long = 0L,
    val updatedTime: Long = 0L
)

@Serializable
data class AgendaTimerDeletionDto(
    val uuid: String = "",
    val deletedAt: Long = 0L
)

@Serializable
data class AgendaTimerSyncRequest(
    val cursor: Long = 0L,
    val deviceId: String = "",
    val deviceName: String = "",
    val timers: List<AgendaTimerDto> = emptyList(),
    val deletions: List<AgendaTimerDeletionDto> = emptyList()
)

@Serializable
data class AgendaTimerSyncResponse(
    val cursor: Long = 0L,
    val serverTime: Long = 0L,
    val timers: List<AgendaTimerDto> = emptyList(),
    val deletions: List<AgendaTimerDeletionDto> = emptyList()
)

object SyncStreams {
    const val JOTTER = "jotter"
    const val AGENDA = "agenda"
    const val AGENDA_TIMERS = "agenda-timers"
    const val CLIPBOARD = "clipboard"

    /** Per-peer cursors of the hub-relayed clipboard and notifications. */
    const val CLIPBOARD_RELAY = "clipboard-relay"
    const val NOTIFICATION_RELAY = "notification-relay"
}

@Serializable
data class ReplicaCounts(
    val notes: Int = 0,
    val events: Int = 0,
    val timers: Int = 0
)

@Serializable
data class AppClientDto(
    val stream: String = "",
    val deviceId: String = "",
    val deviceName: String = "",
    val lastSyncAt: Long = 0L,
    val lastPushed: Int = 0,
    val lastPulled: Int = 0
)

@Serializable
data class StreamStatusDto(
    val id: String = "",
    val lastSyncAt: Long = 0L,
    val lastOk: Boolean = false,
    val lastVia: String = "",
    val lastTarget: String = "",
    val lastErrorAt: Long = 0L,
    /** Text of the last failure, empty while the stream never failed. */
    val lastError: String = ""
)

@Serializable
data class StatusResponse(
    val status: String = "ok",
    val name: String = BuildInfo.NAME,
    val version: String = BuildInfo.VERSION,
    val deviceId: String = "",
    val deviceName: String = "",
    val loopbackPort: Int = DEFAULT_LOOPBACK_PORT,
    val lanPort: Int = DEFAULT_LAN_PORT,
    val hubConfigured: Boolean = false,
    val hubUrl: String = "",
    val preferredLink: String? = null,
    val links: List<LinkDto> = emptyList(),
    val peers: List<PeerDto> = emptyList(),
    val apps: List<AppClientDto> = emptyList(),
    val streams: List<StreamStatusDto> = emptyList(),
    val replicas: ReplicaCounts = ReplicaCounts(),
    val transports: List<TransportDto> = emptyList(),
    val network: String = "unknown",
    val modules: List<ModuleStatusDto> = emptyList(),
    val serverTime: Long = 0L
)

@Serializable
data class SyncHistorySampleDto(
    val t: Long = 0L,
    val stream: String = "",
    val ok: Boolean = false,
    val via: String = "",
    val target: String = "",
    val pushed: Int = 0,
    val pulled: Int = 0
)

@Serializable
data class SyncHistoryResponse(
    val samples: List<SyncHistorySampleDto> = emptyList()
)

@Serializable
data class TokenUpdateRequest(
    val token: String = ""
)

@Serializable
data class TokenUpdateResponse(
    val ok: Boolean = true,
    val message: String = ""
)

/**
 * One clipboard entry. [kind] is `text`, `image` or `files`; binary payloads
 * travel as blobs referenced by [blobId] (sha256), so a repeated copy costs
 * nothing on the wire. [skipped] marks an item above the size limit: the
 * metadata arrived, the bytes did not.
 */
/**
 * One file payload of a clipboard item. A copy of several files travels as a
 * single item with a list of these, instead of one item per file, so the other
 * side can put all of them on its clipboard at once.
 */
@Serializable
data class ClipboardBlobDto(
    val blobId: String = "",
    val fileName: String = "",
    val mimeType: String = "text/plain",
    val sizeBytes: Long = 0L
)

@Serializable
data class ClipboardItemDto(
    val itemId: String = "",
    val kind: String = "text",
    val text: String = "",
    /** Text too big for one relay frame travels as a blob; this is its id. */
    val textRef: String = "",
    val blobId: String = "",
    val fileName: String = "",
    val mimeType: String = "text/plain",
    val sizeBytes: Long = 0L,
    val originDeviceId: String = "",
    val originName: String = "",
    val createdAt: Long = 0L,
    val applied: Boolean = false,
    val skipped: Boolean = false,
    val blobs: List<ClipboardBlobDto> = emptyList(),
    /** Monotonic cursor sequence supplied by the source; older peers send 0. */
    val syncSeq: Long = 0L
) {
    /**
     * Every file payload of the item. Older peers only fill [blobId], so the
     * single-blob layout stays valid and is treated as a list of one.
     */
    fun fileBlobs(): List<ClipboardBlobDto> {
        val list = blobs.filter { it.blobId.isNotBlank() }
        if (list.isNotEmpty()) return list
        if (blobId.isBlank()) return emptyList()
        return listOf(ClipboardBlobDto(blobId, fileName, mimeType, sizeBytes))
    }
}

@Serializable
data class ClipboardItemsResponse(
    val items: List<ClipboardItemDto> = emptyList(),
    val nextSince: Long = 0L,
    val paused: Boolean = false
)

@Serializable
data class ClipboardPublishResponse(
    val item: ClipboardItemDto = ClipboardItemDto(),
    val stored: Boolean = false,
    val reason: String = ""
)

@Serializable
data class ClipboardPauseRequest(
    val paused: Boolean = false
)

@Serializable
data class ClipboardStateResponse(
    val enabled: Boolean = false,
    val paused: Boolean = false,
    val maxBytes: Long = 0L,
    val history: Int = 0,
    val items: Int = 0,
    val bytes: Long = 0L
)

@Serializable
data class ClipboardApplyResponse(
    val applied: Boolean = false
)

/**
 * One mirrored system notification. [body] carries the full text the source
 * exposed (Android bigText/lines flattened, desktop Notify body as-is).
 * Display-only: no remote dismiss/reply.
 */
@Serializable
data class NotificationItemDto(
    val itemId: String = "",
    val sourceKey: String = "",
    val appId: String = "",
    val appName: String = "",
    val title: String = "",
    val body: String = "",
    val urgency: Int = 1,
    val originDeviceId: String = "",
    val originName: String = "",
    val createdAt: Long = 0L,
    val applied: Boolean = false
)

@Serializable
data class NotificationItemsResponse(
    val items: List<NotificationItemDto> = emptyList(),
    val nextSince: Long = 0L,
    val paused: Boolean = false
)

@Serializable
data class NotificationPublishResponse(
    val item: NotificationItemDto = NotificationItemDto(),
    val stored: Boolean = false,
    val reason: String = ""
)

@Serializable
data class NotificationPauseRequest(
    val paused: Boolean = false
)

@Serializable
data class NotificationStateResponse(
    val enabled: Boolean = false,
    val paused: Boolean = false,
    val history: Int = 0,
    val items: Int = 0,
    /** This device publishes its own popups to the peers. */
    val capture: Boolean = true,
    /** This device draws what arrives from the peers. */
    val apply: Boolean = true
)

@Serializable
data class NotificationApplyResponse(
    val applied: Boolean = false
)

@Serializable
data class BlobUploadResponse(
    val id: String = "",
    val sizeBytes: Long = 0L
)

/** Answer of `POST /v1/streams/refresh`: what the app got from one forced round. */
@Serializable
data class StreamsRefreshResponse(
    val ok: Boolean = true,
    /** Streams the peer pass moved in this round. */
    val changed: Int = 0
)

// --- Clipboard and notifications over the hub relay -------------------------
//
// They ride the same relay inbox as the app streams, under their own frame
// kinds, because the direct path needs the peer to be reachable and two
// devices on different networks are not.

/** One clipboard item (`clipitem`). */
@Serializable
data class RelayClipItemFrame(
    val item: ClipboardItemDto = ClipboardItemDto()
)

/** A slice of an image or a file (`clipblob`); the item frame comes after it. */
@Serializable
data class RelayClipBlobFrame(
    val blobId: String = "",
    val offset: Long = 0L,
    val total: Long = 0L,
    /** Base64 of the slice, sized to fit one hub frame. */
    val data: String = "",
    /** Stable transfer id; older peers omit it and we fall back to [blobId]. */
    val transferId: String = "",
    /** Negotiated chunk size in bytes; 0 means the legacy 128 KiB protocol. */
    val chunkSize: Int = 0,
    /** Transfer protocol version; old frames decode as 1. */
    val protocol: Int = 1
)

/** One notification entry (`notifitem`). */
@Serializable
data class RelayNotifFrame(
    val item: NotificationItemDto = NotificationItemDto()
)

/**
 * Where the sender stopped, sent every [RelayClipboard.CATCHUP_INTERVAL_MS]
 * so a lost frame is repaired and an offline peer catches up. The answer is
 * not a reply frame: the peer pushes the items and payloads straight back.
 *
 * [haveItemIds] is the authority, not the cursor: clocks and gaps do not
 * matter when the peer says exactly which items the replica already holds.
 */
@Serializable
data class RelayCatchUpFrame(
    val sinceClipboard: Long = 0L,
    val sinceNotifications: Long = 0L,
    val missingBlobs: List<String> = emptyList(),
    val haveItemIds: List<String> = emptyList(),
    val haveNotificationIds: List<String> = emptyList(),
    /** Transfer protocol version; old frames decode as 1. */
    val protocol: Int = 1,
    /** Content this receiver already validated and persisted. */
    val verifiedBlobs: List<String> = emptyList(),
    /** Items whose payloads are validated and stored locally. */
    val verifiedItems: List<String> = emptyList(),
    /** Exact missing intervals for interrupted incoming transfers. */
    val missingTransfers: List<RelayMissingTransfer> = emptyList()
)
