/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Atena Sync
 */

package com.openappslabs.sync

import kotlinx.serialization.Serializable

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
data class RegisterInstanceRequest(
    val instanceId: String = "",
    val name: String = "",
    val markers: List<String> = emptyList(),
    val enabled: Boolean = true
)

@Serializable
data class SetMarkersRequest(
    val markers: List<String> = emptyList()
)

@Serializable
data class DiscoverRequest(
    val marker: String = "",
    val deviceId: String = "",
    val instanceId: String = "",
    /** When true, also include remote peers' advertised instances (LAN). */
    val includeRemote: Boolean = true
)

@Serializable
data class DiscoverResponse(
    val instances: List<InstanceDto> = emptyList()
)

@Serializable
data class DevicesResponse(
    val local: DeviceDto = DeviceDto(),
    val peers: List<DeviceDto> = emptyList()
)

@Serializable
data class DeviceDto(
    val deviceId: String = "",
    val deviceName: String = "",
    val host: String = "",
    val port: Int = 0,
    val lastSeenAt: Long = 0L,
    val local: Boolean = false
)

@Serializable
data class GrantRequest(
    val localInstanceId: String = "",
    val remoteDeviceId: String = "",
    val remoteInstanceId: String = "",
    val marker: String = ""
)

@Serializable
data class GrantDto(
    val id: String = "",
    val localInstanceId: String = "",
    val remoteDeviceId: String = "",
    val remoteInstanceId: String = "",
    val marker: String = "",
    val createdAt: Long = 0L
)

@Serializable
data class GrantsResponse(
    val grants: List<GrantDto> = emptyList()
)

@Serializable
data class SendMessageRequest(
    val fromInstanceId: String = "",
    val toInstanceId: String = "",
    val toDeviceId: String = "",
    val marker: String = "",
    val contentType: String = "application/octet-stream",
    /** Base64 payload — apps own the bytes; daemon does not interpret. */
    val payloadBase64: String = ""
)

@Serializable
data class BroadcastRequest(
    val fromInstanceId: String = "",
    val marker: String = "",
    val contentType: String = "application/octet-stream",
    val payloadBase64: String = ""
)

@Serializable
data class MessageDto(
    val id: String = "",
    val fromInstanceId: String = "",
    val fromDeviceId: String = "",
    val toInstanceId: String = "",
    val toDeviceId: String = "",
    val marker: String = "",
    val contentType: String = "",
    val payloadBase64: String = "",
    val createdAt: Long = 0L,
    val delivered: Boolean = false
)

@Serializable
data class MessagesResponse(
    val messages: List<MessageDto> = emptyList()
)

@Serializable
data class SendMessageResponse(
    val id: String = "",
    val deliveredLocal: Boolean = false,
    val deliveredRemote: Int = 0
)

@Serializable
data class BusEventDto(
    val id: Long = 0L,
    val type: String = "",
    val at: Long = 0L,
    val payload: String = ""
)

@Serializable
data class EventsResponse(
    val events: List<BusEventDto> = emptyList(),
    val nextSince: Long = 0L
)

object BusEventTypes {
    const val DEVICE_CONNECTED = "device.connected"
    const val DEVICE_DISCONNECTED = "device.disconnected"
    const val INSTANCE_REGISTERED = "instance.registered"
    const val INSTANCE_REMOVED = "instance.removed"
    const val INSTANCE_AVAILABLE = "instance.available"
    const val INSTANCE_UNAVAILABLE = "instance.unavailable"
    const val MARKERS_UPDATED = "markers.updated"
    const val PERMISSIONS_UPDATED = "permissions.updated"
    const val MESSAGE_RECEIVED = "message.received"
    const val MESSAGE_DELIVERED = "message.delivered"
    const val TRANSPORT_CHANGED = "transport.changed"
}

object AtenaMarkers {
    const val NOTES = "atena.notes"
    const val AGENDA = "atena.agenda"
    const val AGENDA_TIMERS = "atena.agenda.timers"
}

@Serializable
data class OkResponse(val ok: Boolean = true)

@Serializable
data class AckMessageRequest(val id: String = "")

// ---------------------------------------------------------------------------
// Atena Protocol v1: universal app streams (see PROTOCOL.md at the repo root).
// The types now come from `atena-sdk-core`, so the daemon, the hub and every
// app serialize the exact same shape. These aliases keep the daemon's internal
// names and avoid touching call sites during the extraction.
// ---------------------------------------------------------------------------

typealias AppStreamDto = com.openappslabs.atena.sdk.model.AppStreamDto
typealias AppStreamSummaryDto = com.openappslabs.atena.sdk.model.AppStreamSummaryDto
typealias AppStreamListResponse = com.openappslabs.atena.sdk.model.AppStreamListResponse
typealias AppStreamPushRequest = com.openappslabs.atena.sdk.model.AppStreamPushRequest
typealias AppStreamConflictResponse = com.openappslabs.atena.sdk.model.AppStreamConflictResponse
typealias AppBlobDto = com.openappslabs.atena.sdk.model.AppBlobDto
typealias AppBlobListResponse = com.openappslabs.atena.sdk.model.AppBlobListResponse
