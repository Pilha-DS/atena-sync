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

import com.openappslabs.atena.sdk.security.PeerSecurity
import com.openappslabs.atena.sdk.security.SdkSecurityManager
import com.openappslabs.atena.sdk.security.SecurityOptions
import com.openappslabs.atena.security.AuthenticatedChannel
import com.openappslabs.atena.security.DeviceCertificate
import com.openappslabs.atena.security.HandshakeAccept
import com.openappslabs.atena.security.HandshakeOffer
import kotlinx.serialization.Serializable
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap

@Serializable
data class SyncSecurityIdentityDto(
    val deviceId: String = "",
    val identityId: String = "",
    val authorityId: String = "",
    val certificate: DeviceCertificate? = null
)

@Serializable
data class SyncSecurityChannelDto(
    val contextId: String = "",
    val peerDeviceId: String = "",
    val peerIdentityId: String = "",
    val sas: String = "",
    val transcriptHash: String = ""
)

@Serializable
data class SyncSecurityStatusDto(
    val enabled: Boolean = true,
    val identity: SyncSecurityIdentityDto = SyncSecurityIdentityDto(),
    val channels: List<SyncSecurityChannelDto> = emptyList(),
    val records: Int = 0,
    val ciphertextOnly: Boolean = true
)

@Serializable
data class SyncHandshakeCompleteRequest(
    val offer: HandshakeOffer = HandshakeOffer(),
    val accept: HandshakeAccept = HandshakeAccept()
)

@Serializable
data class SyncHandshakeAcceptedDto(
    val accept: HandshakeAccept = HandshakeAccept(),
    val channel: SyncSecurityChannelDto = SyncSecurityChannelDto()
)

@Serializable
data class SyncSecurityRecordDto(
    val recordId: String = "",
    val kind: String = "",
    val payload: String = "",
    val createdAt: Long = 0L
)

@Serializable
data class SyncSecurityRecordsResponse(
    val records: List<SyncSecurityRecordDto> = emptyList()
)

/**
 * Sync instance security facade. The daemon owns its own device identity and
 * derives an authenticated transport channel key per peer instance; content
 * contexts stay in the app SDK and are never opened here.
 */
class SyncSecurity(
    database: Database,
    dataDir: Path,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val manager: SdkSecurityManager = SdkSecurityManager(
        SecurityOptions(
            enabled = true,
            deviceId = database.deviceId(),
            accountId = "sync:${database.deviceId()}",
            scope = "SYNC_CHANNEL",
            storageDirectory = dataDir.resolve("security-sync"),
            clock = { clock() }
        )
    )
) {
    private val database = database
    private val peer = PeerSecurity(manager)
    private val channels = ConcurrentHashMap<String, AuthenticatedChannel>()

    fun identity(): SyncSecurityIdentityDto = SyncSecurityIdentityDto(
        deviceId = manager.deviceId,
        identityId = manager.identityId,
        authorityId = manager.authorityId.orEmpty(),
        certificate = manager.ownCertificate()
    )

    /** Channel context is separate from every app content context. */
    fun channelContextFor(peerDeviceId: String): String {
        val pair = listOf(manager.deviceId, peerDeviceId.trim()).sorted().joinToString(":")
        return "sync-channel:$pair"
    }

    fun createOffer(peerDeviceId: String, now: Long = clock()): HandshakeOffer {
        require(peerDeviceId.isNotBlank()) { "peerDeviceId required" }
        return peer.createHandshakeOffer(channelContextFor(peerDeviceId), now)
    }

    fun acceptOffer(offer: HandshakeOffer, now: Long = clock()): Pair<HandshakeAccept, SyncSecurityChannelDto> {
        if (!offer.contextId.startsWith("sync-channel:")) {
            throw IllegalArgumentException("not a sync channel context")
        }
        val (accept, channel) = peer.acceptHandshake(offer, now)
        val dto = channelDto(channel)
        channels[channel.contextId] = channel
        return accept to dto
    }

    fun completeOffer(
        offer: HandshakeOffer,
        accept: HandshakeAccept,
        now: Long = clock()
    ): SyncSecurityChannelDto {
        val channel = peer.completeHandshake(offer, accept, now)
        val dto = channelDto(channel)
        channels[channel.contextId] = channel
        return dto
    }

    /** Seals a transit frame with the established channel key, never content keys. */
    fun sealChannel(contextId: String, plaintext: ByteArray, nonce: ByteArray): ByteArray {
        val channel = channels[contextId] ?: throw IllegalStateException("no channel for $contextId")
        return channel.seal(plaintext, nonce, contextId.toByteArray(Charsets.UTF_8))
    }

    fun openChannel(contextId: String, ciphertext: ByteArray, nonce: ByteArray): ByteArray {
        val channel = channels[contextId] ?: throw IllegalStateException("no channel for $contextId")
        return channel.open(ciphertext, nonce, contextId.toByteArray(Charsets.UTF_8))
    }

    fun status(): SyncSecurityStatusDto = SyncSecurityStatusDto(
        identity = identity(),
        channels = channels.values.map(::channelDto),
        records = database.read { connection ->
            connection.query("SELECT COUNT(*) FROM security_records") { it.getInt(1) } ?: 0
        }
    )

    /** Lists opaque signed records stored by the daemon. */
    fun records(kind: String? = null): List<SyncSecurityRecordDto> = database.read { connection ->
        val sql = if (kind.isNullOrBlank()) {
            "SELECT record_id, kind, payload, created_at FROM security_records ORDER BY created_at LIMIT 500"
        } else {
            "SELECT record_id, kind, payload, created_at FROM security_records WHERE kind = ? ORDER BY created_at LIMIT 500"
        }
        if (kind.isNullOrBlank()) {
            connection.queryList(sql) {
                SyncSecurityRecordDto(
                    recordId = it.getString(1),
                    kind = it.getString(2),
                    payload = it.getString(3),
                    createdAt = it.getLong(4)
                )
            }
        } else {
            connection.queryList(sql, kind) {
                SyncSecurityRecordDto(
                    recordId = it.getString(1),
                    kind = it.getString(2),
                    payload = it.getString(3),
                    createdAt = it.getLong(4)
                )
            }
        }
    }

    /** Returns `true` when stored (or idempotent), `false` on conflicting payload. */
    fun putRecord(record: SyncSecurityRecordDto): Boolean = database.write { connection ->
        if (record.recordId.isBlank() || record.kind.isBlank() || record.payload.isBlank()) {
            return@write false
        }
        val existing = connection.query(
            "SELECT kind, payload FROM security_records WHERE record_id = ?", record.recordId
        ) { Pair(it.getString(1) ?: "", it.getString(2) ?: "") }
        if (existing != null) {
            return@write existing.first == record.kind && existing.second == record.payload
        }
        connection.execute(
            "INSERT INTO security_records(record_id, kind, payload, created_at) VALUES(?,?,?,?)",
            record.recordId, record.kind, record.payload,
            record.createdAt.coerceAtLeast(0L)
        )
        true
    }

    private fun channelDto(channel: AuthenticatedChannel): SyncSecurityChannelDto =
        SyncSecurityChannelDto(
            contextId = channel.contextId,
            peerDeviceId = channel.peerDeviceId,
            peerIdentityId = channel.peerIdentityId,
            sas = channel.sas,
            transcriptHash = channel.transcriptHash
        )
}
