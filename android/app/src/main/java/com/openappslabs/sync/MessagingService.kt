/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Atena Sync
 */

package com.openappslabs.sync

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.timeout
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import kotlinx.serialization.json.Json
import org.slf4j.LoggerFactory
import java.util.Base64
import java.util.UUID

/**
 * Opaque bus: grants gate delivery; payloads are never interpreted.
 * Local inbox + optional forward to LAN peers via preferred connection.
 */
class MessagingService(
    private val database: Database,
    private val instances: InstanceRegistry,
    private val events: EventBus,
    private val connections: ConnectionManager,
    private val peers: PeerRegistry,
    private val http: HttpClient = defaultHttp()
) {
    private val log = LoggerFactory.getLogger(MessagingService::class.java)

    fun addGrant(request: GrantRequest): GrantDto {
        val localId = request.localInstanceId.trim()
        require(localId.isNotEmpty()) { "localInstanceId required" }
        require(instances.get(localId) != null) { "unknown local instance" }
        val remoteDevice = request.remoteDeviceId.trim()
        require(remoteDevice.isNotEmpty()) { "remoteDeviceId required" }
        val id = UUID.randomUUID().toString()
        val now = System.currentTimeMillis()
        val grant = GrantDto(
            id = id,
            localInstanceId = localId,
            remoteDeviceId = remoteDevice,
            remoteInstanceId = request.remoteInstanceId.trim(),
            marker = request.marker.trim().lowercase(),
            createdAt = now
        )
        database.write { connection ->
            connection.execute(
                """
                INSERT INTO message_grants(
                    id, local_instance_id, remote_device_id, remote_instance_id, marker, created_at
                ) VALUES(?,?,?,?,?,?)
                """.trimIndent(),
                grant.id,
                grant.localInstanceId,
                grant.remoteDeviceId,
                grant.remoteInstanceId,
                grant.marker,
                grant.createdAt
            )
        }
        events.emitGrant(BusEventTypes.PERMISSIONS_UPDATED, grant)
        return grant
    }

    fun listGrants(localInstanceId: String = ""): List<GrantDto> =
        database.read { connection ->
            if (localInstanceId.isBlank()) {
                connection.queryList(
                    """
                    SELECT id, local_instance_id, remote_device_id, remote_instance_id, marker, created_at
                    FROM message_grants ORDER BY created_at DESC
                    """.trimIndent()
                ) { rs ->
                    GrantDto(
                        id = rs.getString(1),
                        localInstanceId = rs.getString(2),
                        remoteDeviceId = rs.getString(3),
                        remoteInstanceId = rs.getString(4),
                        marker = rs.getString(5),
                        createdAt = rs.getLong(6)
                    )
                }
            } else {
                connection.queryList(
                    """
                    SELECT id, local_instance_id, remote_device_id, remote_instance_id, marker, created_at
                    FROM message_grants WHERE local_instance_id = ? ORDER BY created_at DESC
                    """.trimIndent(),
                    localInstanceId.trim()
                ) { rs ->
                    GrantDto(
                        id = rs.getString(1),
                        localInstanceId = rs.getString(2),
                        remoteDeviceId = rs.getString(3),
                        remoteInstanceId = rs.getString(4),
                        marker = rs.getString(5),
                        createdAt = rs.getLong(6)
                    )
                }
            }
        }

    fun revokeGrant(grantId: String): Boolean {
        val id = grantId.trim()
        if (id.isEmpty()) return false
        val removed = database.write { connection ->
            connection.execute("DELETE FROM message_grants WHERE id = ?", id)
        }
        if (removed > 0) {
            events.emit(BusEventTypes.PERMISSIONS_UPDATED, """{"id":"$id","revoked":true}""")
        }
        return removed > 0
    }

    fun isGranted(
        localInstanceId: String,
        remoteDeviceId: String,
        remoteInstanceId: String = "",
        marker: String = ""
    ): Boolean {
        val grants = listGrants(localInstanceId)
        return grants.any { grant ->
            grant.remoteDeviceId == remoteDeviceId &&
                (grant.remoteInstanceId.isEmpty() || grant.remoteInstanceId == remoteInstanceId) &&
                (grant.marker.isEmpty() || grant.marker.equals(marker, ignoreCase = true))
        }
    }

    fun enqueueLocal(message: MessageDto): MessageDto {
        database.write { connection ->
            connection.execute(
                """
                INSERT INTO message_inbox(
                    id, from_instance_id, from_device_id, to_instance_id, to_device_id,
                    marker, content_type, payload_b64, created_at, delivered
                ) VALUES(?,?,?,?,?,?,?,?,?,0)
                """.trimIndent(),
                message.id,
                message.fromInstanceId,
                message.fromDeviceId,
                message.toInstanceId,
                message.toDeviceId,
                message.marker,
                message.contentType,
                message.payloadBase64,
                message.createdAt
            )
        }
        events.emitMessage(BusEventTypes.MESSAGE_RECEIVED, message)
        return message
    }

    /** Accept a delivery from a remote peer (already authenticated at HTTP layer). */
    fun acceptRemoteDelivery(message: MessageDto): Boolean {
        val local = instances.get(message.toInstanceId) ?: return false
        if (!local.enabled) return false
        if (!isGranted(
                localInstanceId = message.toInstanceId,
                remoteDeviceId = message.fromDeviceId,
                remoteInstanceId = message.fromInstanceId,
                marker = message.marker
            )
        ) {
            // Shared pairing token already authenticated this peer; mint a grant
            // so first contact does not require a race on both apps' ensurePeerGrants.
            runCatching {
                addGrant(
                    GrantRequest(
                        localInstanceId = message.toInstanceId,
                        remoteDeviceId = message.fromDeviceId,
                        remoteInstanceId = message.fromInstanceId,
                        marker = message.marker
                    )
                )
            }.onFailure {
                log.info(
                    "rejecting delivery: no grant for {} from {}",
                    message.toInstanceId,
                    message.fromDeviceId
                )
                return false
            }
        }
        enqueueLocal(message.copy(toDeviceId = database.deviceId()))
        return true
    }

    fun pullInbox(toInstanceId: String, afterId: String = "", limit: Int = 100): List<MessageDto> {
        val id = toInstanceId.trim()
        if (id.isEmpty()) return emptyList()
        val capped = limit.coerceIn(1, 500)
        return database.read { connection ->
            if (afterId.isBlank()) {
                connection.queryList(
                    """
                    SELECT id, from_instance_id, from_device_id, to_instance_id, to_device_id,
                           marker, content_type, payload_b64, created_at, delivered
                    FROM message_inbox WHERE to_instance_id = ?
                    ORDER BY created_at ASC LIMIT ?
                    """.trimIndent(),
                    id, capped
                ) { mapMessage(it) }
            } else {
                connection.queryList(
                    """
                    SELECT id, from_instance_id, from_device_id, to_instance_id, to_device_id,
                           marker, content_type, payload_b64, created_at, delivered
                    FROM message_inbox
                    WHERE to_instance_id = ? AND created_at > COALESCE(
                        (SELECT created_at FROM message_inbox WHERE id = ?), 0
                    )
                    ORDER BY created_at ASC LIMIT ?
                    """.trimIndent(),
                    id, afterId.trim(), capped
                ) { mapMessage(it) }
            }
        }
    }

    fun ack(messageId: String): Boolean {
        val id = messageId.trim()
        if (id.isEmpty()) return false
        val n = database.write { connection ->
            connection.execute("UPDATE message_inbox SET delivered = 1 WHERE id = ?", id)
        }
        return n > 0
    }

    suspend fun send(request: SendMessageRequest): SendMessageResponse {
        val from = request.fromInstanceId.trim()
        val to = request.toInstanceId.trim()
        require(from.isNotEmpty()) { "fromInstanceId required" }
        require(to.isNotEmpty()) { "toInstanceId required" }
        require(instances.get(from) != null) { "unknown local fromInstanceId" }
        require(decodePayload(request.payloadBase64) != null) { "invalid payloadBase64" }

        val marker = request.marker.trim().lowercase()
        val targets = instances.discover(
            marker = marker,
            deviceId = request.toDeviceId,
            instanceId = to,
            includeRemote = true
        ).filter { it.instanceId == to }

        val message = MessageDto(
            id = UUID.randomUUID().toString(),
            fromInstanceId = from,
            fromDeviceId = database.deviceId(),
            toInstanceId = to,
            toDeviceId = request.toDeviceId.trim().ifBlank {
                targets.firstOrNull()?.deviceId.orEmpty()
            },
            marker = marker,
            contentType = request.contentType.ifBlank { "application/octet-stream" },
            payloadBase64 = request.payloadBase64,
            createdAt = System.currentTimeMillis()
        )

        var deliveredLocal = false
        var deliveredRemote = 0

        val localTarget = instances.get(to)
        if (localTarget != null && localTarget.enabled) {
            enqueueLocal(message.copy(toDeviceId = database.deviceId()))
            deliveredLocal = true
            events.emitMessage(BusEventTypes.MESSAGE_DELIVERED, message)
        }

        for (target in targets) {
            if (target.deviceId == database.deviceId()) continue
            if (!isGranted(
                    localInstanceId = from,
                    remoteDeviceId = target.deviceId,
                    remoteInstanceId = target.instanceId,
                    marker = marker
                )
            ) {
                val granted = runCatching {
                    addGrant(
                        GrantRequest(
                            localInstanceId = from,
                            remoteDeviceId = target.deviceId,
                            remoteInstanceId = target.instanceId,
                            marker = marker
                        )
                    )
                }.isSuccess
                if (!granted) {
                    log.debug("skip remote {}: no grant from {}", target.instanceId, from)
                    continue
                }
            }
            if (forwardToPeer(target.deviceId, message.copy(toDeviceId = target.deviceId))) {
                deliveredRemote++
                events.emitMessage(
                    BusEventTypes.MESSAGE_DELIVERED,
                    message.copy(toDeviceId = target.deviceId)
                )
            }
        }

        return SendMessageResponse(
            id = message.id,
            deliveredLocal = deliveredLocal,
            deliveredRemote = deliveredRemote
        )
    }

    suspend fun broadcast(request: BroadcastRequest): SendMessageResponse {
        val from = request.fromInstanceId.trim()
        require(from.isNotEmpty()) { "fromInstanceId required" }
        require(instances.get(from) != null) { "unknown local fromInstanceId" }
        val marker = request.marker.trim().lowercase()
        require(marker.isNotEmpty()) { "marker required for broadcast" }
        require(decodePayload(request.payloadBase64) != null) { "invalid payloadBase64" }

        val targets = instances.discover(marker = marker, includeRemote = true)
            .filter { it.instanceId != from }

        var deliveredLocal = 0
        var deliveredRemote = 0
        var lastId = ""

        for (target in targets) {
            val result = send(
                SendMessageRequest(
                    fromInstanceId = from,
                    toInstanceId = target.instanceId,
                    toDeviceId = target.deviceId,
                    marker = marker,
                    contentType = request.contentType,
                    payloadBase64 = request.payloadBase64
                )
            )
            lastId = result.id
            if (result.deliveredLocal) deliveredLocal++
            deliveredRemote += result.deliveredRemote
        }

        return SendMessageResponse(
            id = lastId.ifBlank { UUID.randomUUID().toString() },
            deliveredLocal = deliveredLocal > 0,
            deliveredRemote = deliveredRemote
        )
    }

    private suspend fun forwardToPeer(deviceId: String, message: MessageDto): Boolean {
        val preferred = connections.preferredId(SyncOperation.JOTTER_TEXT)
        if (preferred != null && preferred.startsWith("hub", ignoreCase = true)) {
            log.debug("skip remote bus forward for {}: preferred link is hub", deviceId)
        }
        val peer = peers.get(deviceId) ?: return false
        if (peer.host.isBlank() || peer.port <= 0) return false
        return runCatching {
            val response = http.post("${peer.baseUrl()}/v1/bus/deliver") {
                timeout { requestTimeoutMillis = 8_000 }
                header(HttpHeaders.Authorization, "Bearer ${database.authToken()}")
                contentType(ContentType.Application.Json)
                setBody(message)
            }
            response.status == HttpStatusCode.OK || response.status.value in 200..299
        }.getOrElse {
            log.debug("forward to {} failed: {}", deviceId, it.message)
            false
        }
    }

    private fun mapMessage(rs: Row): MessageDto =
        MessageDto(
            id = rs.getString(1).orEmpty(),
            fromInstanceId = rs.getString(2).orEmpty(),
            fromDeviceId = rs.getString(3).orEmpty(),
            toInstanceId = rs.getString(4).orEmpty(),
            toDeviceId = rs.getString(5).orEmpty(),
            marker = rs.getString(6).orEmpty(),
            contentType = rs.getString(7).orEmpty(),
            payloadBase64 = rs.getString(8).orEmpty(),
            createdAt = rs.getLong(9),
            delivered = rs.getInt(10) != 0
        )

    companion object {
        fun decodePayload(b64: String): ByteArray? =
            runCatching { Base64.getDecoder().decode(b64) }.getOrNull()

        private fun defaultHttp(): HttpClient {
            val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
            return HttpClient(CIO) {
                expectSuccess = false
                install(ContentNegotiation) { json(json) }
                install(HttpTimeout) {
                    connectTimeoutMillis = 3_000
                    requestTimeoutMillis = 8_000
                }
            }
        }
    }
}
