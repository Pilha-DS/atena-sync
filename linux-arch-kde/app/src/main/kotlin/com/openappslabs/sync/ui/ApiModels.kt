/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Atena Sync
 */

package com.openappslabs.sync.ui

import kotlinx.serialization.Serializable

@Serializable
data class SetupResponse(
    val token: String = "",
    val loopbackUrl: String = "",
    val deviceId: String = "",
    val deviceName: String = ""
)

@Serializable
data class PeerDto(
    val deviceId: String = "",
    val deviceName: String = "",
    val host: String = "",
    val port: Int = 0,
    val lastSeenAt: Long = 0L,
    val latencyMs: Long? = null,
    val paired: Boolean = false
)

@Serializable
data class PairOffer(
    val fromDeviceId: String = "",
    val fromDeviceName: String = "",
    val fromHost: String = "",
    val fromPort: Int = 0,
    val at: Long = 0L
)

@Serializable
data class PairStatusResponse(
    val localDeviceId: String = "",
    val localDeviceName: String = "",
    val pairedDeviceIds: List<String> = emptyList(),
    val pairedDevices: List<PeerDto> = emptyList(),
    val nearby: List<PeerDto> = emptyList(),
    val inbox: List<PairOffer> = emptyList(),
    val outgoing: List<PairOffer> = emptyList()
)

@Serializable
data class PairActionResponse(
    val ok: Boolean = true,
    val message: String = ""
)

@Serializable
data class PairDeviceRequest(
    val deviceId: String = ""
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

@Serializable
data class TransportDto(
    val id: String = "",
    val enabled: Boolean = false,
    val available: Boolean = false,
    val reason: String = "",
    val implemented: Boolean = true,
    val medium: String = "",
    val role: String = "",
    val mediumLabel: String = "",
    val roleLabel: String = "",
    val label: String = ""
)

@Serializable
data class TransportsResponse(
    val transports: List<TransportDto> = emptyList(),
    val network: String = "unknown"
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
data class ReplicaCounts(
    val notes: Int = 0,
    val events: Int = 0,
    val timers: Int = 0
)

@Serializable
data class DirectionDto(
    val ok: Boolean = false,
    val latencyMs: Long? = null,
    val bytes: Long = 0L,
    val items: Long = 0L,
    val failures: Int = 0,
    val lastAt: Long = 0L,
    val bytesPerSec: Double = 0.0
)

@Serializable
data class DirectionsDto(
    val outbound: DirectionDto = DirectionDto(),
    val inbound: DirectionDto = DirectionDto()
)

@Serializable
data class LinkDto(
    val id: String = "",
    val kind: String = "",
    val available: Boolean = false,
    val latencyMs: Long? = null,
    val label: String = "",
    val score: Double = 0.0,
    /** Scored lane identity (`p2p_lan`, `client_ap_pc_host`, `hub`, …). */
    val method: String = "",
    val peerDeviceId: String? = null,
    val directions: DirectionsDto? = null
)

@Serializable
data class ApInfoResponse(
    val implemented: Boolean = false,
    val active: Boolean = false,
    /** `host` when this device created the AP, `client` when it joined a peer's. */
    val role: String = "none",
    val ssid: String = "",
    val psk: String = "",
    val hidden: Boolean = true,
    val host: String = "",
    val port: Int = 0,
    val channel: Int = 0,
    val reason: String = "",
    val link: String = ""
)

@Serializable
data class ApStatusResponse(
    val implemented: Boolean = false,
    val active: Boolean = false,
    val role: String = "none",
    val ssid: String = "",
    val channel: Int = 0,
    val interfaceName: String = "",
    val host: String = "",
    val reason: String = ""
)

@Serializable
data class ApSettingsRequest(
    val auto_connect: Boolean? = null,
    val role: String? = null
)

@Serializable
data class ApSettingsResponse(
    val ok: Boolean = true,
    val autoConnect: Boolean = false,
    val role: String = "auto",
    val effectiveRole: String = "",
    val message: String = ""
)

@Serializable
data class StatusResponse(
    val status: String = "ok",
    val name: String = "",
    val version: String = "",
    val deviceId: String = "",
    val deviceName: String = "",
    val loopbackPort: Int = 18765,
    val lanPort: Int = 18766,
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
data class InstanceDto(
    val instanceId: String = "",
    val name: String = "",
    val markers: List<String> = emptyList(),
    val enabled: Boolean = true,
    val deviceId: String = "",
    val createdAt: Long = 0L,
    val updatedAt: Long = 0L
)

@Serializable
data class InstancesListResponse(
    val instances: List<InstanceDto> = emptyList()
)

@Serializable
data class ClipboardItemDto(
    val itemId: String = "",
    val kind: String = "text",
    val text: String = "",
    val blobId: String = "",
    val fileName: String = "",
    val mimeType: String = "text/plain",
    val sizeBytes: Long = 0L,
    val originDeviceId: String = "",
    val originName: String = "",
    val createdAt: Long = 0L,
    val applied: Boolean = false,
    val skipped: Boolean = false
)

@Serializable
data class ClipboardItemsResponse(
    val items: List<ClipboardItemDto> = emptyList(),
    val nextSince: Long = 0L,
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
data class ClipboardPauseRequest(
    val paused: Boolean = false
)

@Serializable
data class ClipboardPublishResponse(
    val item: ClipboardItemDto = ClipboardItemDto(),
    val stored: Boolean = false,
    val reason: String = ""
)

@Serializable
data class ClipboardApplyResponse(
    val applied: Boolean = false
)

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
data class NotificationStateResponse(
    val enabled: Boolean = false,
    val paused: Boolean = false,
    val history: Int = 0,
    val items: Int = 0,
    val capture: Boolean = true,
    val apply: Boolean = true
)

@Serializable
data class NotificationPauseRequest(
    val paused: Boolean = false
)

@Serializable
data class NotificationApplyResponse(
    val applied: Boolean = false
)

/** One lane of the scoring plan, as returned by `GET /v1/transports/plan`. */
@Serializable
data class TransportChoiceDto(
    val method: String = "",
    val score: Double? = null,
    val eligible: Boolean = true,
    val blockers: List<String> = emptyList(),
    val inCooldown: Boolean = false,
    val interfaceName: String? = null,
    val rateBytesPerSec: Double = 0.0,
    val latencyMs: Long? = null,
    val label: String = ""
)

/** The decision for one peer; `selected` is null when everything is blocked. */
@Serializable
data class TransportPlanDto(
    val deviceId: String = "",
    val selected: String? = null,
    val selectedLabel: String = "",
    val candidates: List<TransportChoiceDto> = emptyList(),
    val holdReason: String? = null
)

@Serializable
data class TransportPlansResponse(
    val plans: List<TransportPlanDto> = emptyList(),
    val network: String = "unknown"
)
