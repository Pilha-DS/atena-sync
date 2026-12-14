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

import com.openappslabs.atena.sdk.store.PushOutcome
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import org.slf4j.LoggerFactory
import java.sql.Connection
import java.sql.ResultSet

/**
 * Local replica of the universal app streams (Atena Protocol v1).
 *
 * The daemon is a peer, not a server of record: it keeps the same converging
 * last-write-wins rule as the hub, so the app can use either (or both) and the
 * replicas settle on their own. The daemon never parses [AppStreamDto.data] —
 * it stores the JSON text and hands it back byte for byte.
 */
class AppStreamStore(
    private val database: Database,
    private val maxSnapshotBytes: Long,
    private val deviceId: () -> String
) : com.openappslabs.atena.sdk.store.AppStreams {
    private val log = LoggerFactory.getLogger(AppStreamStore::class.java)

    override fun list(limit: Int): List<AppStreamSummaryDto> = database.read { connection ->
        connection.queryList(
            """
            SELECT app_id, atena_id, contract, revision, updated_at, size, deleted, server_time,
                   origin_device_id, security_profile, security_version
            FROM app_streams
            ORDER BY updated_at DESC
            LIMIT ?
            """.trimIndent(),
            limit.coerceAtLeast(1)
        ) { it.readSummary() }
    }

    override fun read(appId: String, atenaId: String): AppStreamDto? = database.read { connection ->
        load(connection, appId, atenaId)
    }

    override fun etag(appId: String, atenaId: String): String? = database.read { connection ->
        connection.query(
            "SELECT revision, digest FROM app_streams WHERE app_id = ? AND atena_id = ?",
            appId, atenaId
        ) { "\"${it.getLong(1)}-${it.getString(2) ?: ""}\"" }
    }

    override fun exists(appId: String, atenaId: String): Boolean = database.read { connection ->
        connection.query(
            "SELECT 1 FROM app_streams WHERE app_id = ? AND atena_id = ?", appId, atenaId
        ) { true } != null
    }

    /** A local app pushed a snapshot: same rules as the hub. */
    override fun push(appId: String, atenaId: String, request: AppStreamPushRequest): PushOutcome {
        if (!Identifiers.contract(request.contract)) return PushOutcome.Invalid
        val encoded = request.data?.toString()
        if (encoded != null && encoded.toByteArray(Charsets.UTF_8).size > maxSnapshotBytes) {
            return PushOutcome.TooLarge
        }
        return database.write { connection ->
            val current = load(connection, appId, atenaId)
            when (com.openappslabs.atena.sdk.security.StreamSecurity.check(current, request)) {
                com.openappslabs.atena.sdk.security.StreamSecurityCheck.OK -> Unit
                com.openappslabs.atena.sdk.security.StreamSecurityCheck.INVALID_SECURE_ENVELOPE ->
                    return@write PushOutcome.InvalidSecureEnvelope
                com.openappslabs.atena.sdk.security.StreamSecurityCheck.DOWNGRADE_REJECTED ->
                    return@write if (current != null) {
                        PushOutcome.Conflict("security downgrade rejected", current)
                    } else {
                        PushOutcome.InvalidSecureEnvelope
                    }
            }
            if (!request.force && current != null && current.contract.isNotEmpty() &&
                current.contract != request.contract
            ) {
                return@write PushOutcome.Conflict(
                    "contract mismatch: stored ${current.contract}, sent ${request.contract}", current
                )
            }
            if (!request.force && request.baseRevision != null && current != null &&
                current.revision != request.baseRevision
            ) {
                return@write PushOutcome.Conflict(
                    "revision mismatch: stored ${current.revision}, based on ${request.baseRevision}", current
                )
            }
            val updatedAt = request.updatedAt.coerceAtLeast(0L)
            // An app may omit the device id; the daemon signs for it so the
            // tie-break between peers is always deterministic.
            val origin = request.originDeviceId.trim().take(128).ifEmpty { deviceId() }
            if (current != null && !request.force &&
                !streamWins(updatedAt, origin, current.updatedAt, current.originDeviceId)
            ) {
                return@write PushOutcome.Ignored(current)
            }
            writeSnapshot(
                connection, appId, atenaId, request.contract, updatedAt, origin, encoded,
                request.securityProfile, request.securityVersion
            )
            log.debug("app stream {}/{} stored (updatedAt={}, {} B)", appId, atenaId, updatedAt, encoded?.length ?: 0)
            PushOutcome.Applied(load(connection, appId, atenaId)!!)
        }
    }

    /** Tombstone; a later, newer push resurrects the stream. */
    override fun delete(appId: String, atenaId: String, version: Long?): AppStreamDto? = database.write { connection ->
        val current = load(connection, appId, atenaId) ?: return@write null
        if (current.deleted) return@write current
        val now = System.currentTimeMillis()
        val updatedAt = maxOf(version ?: 0L, now)
        writeTombstone(
            connection, appId, atenaId, updatedAt, current.originDeviceId.ifEmpty { deviceId() }, now,
            current.securityProfile, current.securityVersion
        )
        load(connection, appId, atenaId)
    }

    /**
     * Applies a snapshot pulled from a peer, when the peer's clock wins. Returns
     * `true` when the local replica changed. Used by [AppReplication].
     */
    override fun applyRemote(remote: AppStreamDto): Boolean = database.write { connection ->
        val current = load(connection, remote.appId, remote.atenaId)
        if (remote.deleted) {
            // A tombstone has no payload; only profile downgrades are checked.
            if (current?.securityProfile == com.openappslabs.atena.sdk.security.StreamSecurity.SECURE &&
                remote.securityProfile != com.openappslabs.atena.sdk.security.StreamSecurity.SECURE
            ) {
                return@write false
            }
        } else {
            when (com.openappslabs.atena.sdk.security.StreamSecurity.check(
                existingProfileRaw = current?.securityProfile,
                existingVersion = current?.securityVersion ?: 0,
                incomingProfileRaw = remote.securityProfile,
                incomingVersion = remote.securityVersion,
                data = remote.data
            )) {
                com.openappslabs.atena.sdk.security.StreamSecurityCheck.OK -> Unit
                else -> return@write false
            }
        }
        if (current != null &&
            !streamWins(remote.updatedAt, remote.originDeviceId, current.updatedAt, current.originDeviceId)
        ) {
            return@write false
        }
        val now = System.currentTimeMillis()
        if (remote.deleted) {
            writeTombstone(
                connection, remote.appId, remote.atenaId, remote.updatedAt,
                remote.originDeviceId.ifEmpty { deviceId() }, now,
                remote.securityProfile, remote.securityVersion
            )
        } else {
            val encoded = remote.data?.toString()
            if (encoded != null && encoded.toByteArray(Charsets.UTF_8).size > maxSnapshotBytes) return@write false
            writeSnapshot(
                connection, remote.appId, remote.atenaId, remote.contract,
                remote.updatedAt, remote.originDeviceId.ifEmpty { deviceId() }, encoded,
                remote.securityProfile, remote.securityVersion
            )
        }
        log.debug("app stream {}/{} pulled from {} (updatedAt={})",
            remote.appId, remote.atenaId, remote.originDeviceId, remote.updatedAt)
        true
    }

    // ---------------------------------------------------------------------
    // Blobs
    // ---------------------------------------------------------------------

    override fun listBlobs(appId: String, atenaId: String, includeDeleted: Boolean): List<AppBlobDto> =
        database.read { connection ->
            val sql = "SELECT app_id, atena_id, name, hash, size, content_type, created_time, updated_time, deleted " +
                "FROM app_blobs WHERE app_id = ? AND atena_id = ? " +
                (if (includeDeleted) "" else "AND deleted = 0 ") +
                "ORDER BY name LIMIT 500"
            connection.queryList(sql, appId, atenaId) { it.readBlob() }
        }

    override fun findBlob(appId: String, atenaId: String, name: String): AppBlobDto? = database.read { connection ->
        connection.query(
            "SELECT app_id, atena_id, name, hash, size, content_type, created_time, updated_time, deleted " +
                "FROM app_blobs WHERE app_id = ? AND atena_id = ? AND name = ? AND deleted = 0",
            appId, atenaId, name
        ) { it.readBlob() }
    }

    /** Upserts the metadata; returns the hash it replaced, if any. */
    override fun putBlob(
        appId: String,
        atenaId: String,
        name: String,
        hash: String,
        size: Long,
        contentType: String
    ): String? = database.write { connection ->
        val now = System.currentTimeMillis()
        val created = connection.query(
            "SELECT created_time FROM app_blobs WHERE app_id = ? AND atena_id = ? AND name = ?",
            appId, atenaId, name
        ) { it.getLong(1) } ?: now
        val previous = connection.query(
            "SELECT hash FROM app_blobs WHERE app_id = ? AND atena_id = ? AND name = ?",
            appId, atenaId, name
        ) { it.getString(1) }
        connection.execute(
            "INSERT INTO app_blobs(app_id, atena_id, name, hash, size, content_type, created_time, " +
                "updated_time, deleted, deleted_at) VALUES(?,?,?,?,?,?,?,?,0,0) " +
                "ON CONFLICT(app_id, atena_id, name) DO UPDATE SET hash = excluded.hash, " +
                "size = excluded.size, content_type = excluded.content_type, " +
                "updated_time = excluded.updated_time, deleted = 0, deleted_at = 0",
            appId, atenaId, name, hash, size, contentType, created, now
        )
        previous
    }

    /** Marks the blob deleted; returns its hash so the bytes can be collected. */
    override fun deleteBlob(appId: String, atenaId: String, name: String): String? = database.write { connection ->
        val hash = connection.query(
            "SELECT hash FROM app_blobs WHERE app_id = ? AND atena_id = ? AND name = ? AND deleted = 0",
            appId, atenaId, name
        ) { it.getString(1) } ?: return@write null
        val now = System.currentTimeMillis()
        connection.execute(
            "UPDATE app_blobs SET deleted = 1, deleted_at = ?, updated_time = ? " +
                "WHERE app_id = ? AND atena_id = ? AND name = ?",
            now, now, appId, atenaId, name
        )
        hash
    }

    /** Hashes still referenced by a live name, so [BlobStore.collect] spares them. */
    override fun referencedBlobHashes(): Set<String> = database.read { connection ->
        connection.queryList("SELECT DISTINCT hash FROM app_blobs WHERE deleted = 0") { it.getString(1) }
            .filterNotNull()
            .toSet()
    }

    override fun blobReferenced(hash: String): Boolean = database.read { connection ->
        connection.query(
            "SELECT 1 FROM app_blobs WHERE hash = ? AND deleted = 0 LIMIT 1", hash
        ) { true } != null
    }

    // ---------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------

    private fun writeSnapshot(
        connection: Connection,
        appId: String,
        atenaId: String,
        contract: String,
        updatedAt: Long,
        origin: String,
        encoded: String?,
        securityProfile: String = com.openappslabs.atena.sdk.security.StreamSecurity.LEGACY,
        securityVersion: Int = 0
    ) {
        val now = System.currentTimeMillis()
        val revision = (connection.query(
            "SELECT revision FROM app_streams WHERE app_id = ? AND atena_id = ?", appId, atenaId
        ) { it.getLong(1) } ?: 0L) + 1
        val bytes = encoded?.toByteArray(Charsets.UTF_8)
        connection.execute(
            """
            INSERT INTO app_streams(app_id, atena_id, contract, revision, content_type, data, digest,
                                    size, updated_at, server_time, origin_device_id, deleted, deleted_at,
                                    security_profile, security_version)
            VALUES(?,?,?,?,'application/json',?,?,?,?,?,?,0,0,?,?)
            ON CONFLICT(app_id, atena_id) DO UPDATE SET
                contract = excluded.contract,
                revision = excluded.revision,
                data = excluded.data,
                digest = excluded.digest,
                size = excluded.size,
                updated_at = excluded.updated_at,
                server_time = excluded.server_time,
                origin_device_id = excluded.origin_device_id,
                deleted = 0,
                deleted_at = 0,
                security_profile = excluded.security_profile,
                security_version = excluded.security_version
            """.trimIndent(),
            appId, atenaId, contract, revision, encoded,
            sha256Hex(bytes ?: ByteArray(0)), bytes?.size ?: 0, updatedAt, now, origin,
            securityProfile, securityVersion.coerceAtLeast(0)
        )
    }

    private fun writeTombstone(
        connection: Connection,
        appId: String,
        atenaId: String,
        updatedAt: Long,
        origin: String,
        now: Long,
        securityProfile: String = com.openappslabs.atena.sdk.security.StreamSecurity.LEGACY,
        securityVersion: Int = 0
    ) {
        val revision = (connection.query(
            "SELECT revision FROM app_streams WHERE app_id = ? AND atena_id = ?", appId, atenaId
        ) { it.getLong(1) } ?: 0L) + 1
        connection.execute(
            """
            INSERT INTO app_streams(app_id, atena_id, contract, revision, content_type, data, digest,
                                    size, updated_at, server_time, origin_device_id, deleted, deleted_at,
                                    security_profile, security_version)
            VALUES(?,?,?,?,'application/json',NULL,'',0,?,?,?,1,?,?,?)
            ON CONFLICT(app_id, atena_id) DO UPDATE SET
                revision = excluded.revision,
                data = NULL,
                digest = '',
                size = 0,
                updated_at = excluded.updated_at,
                server_time = excluded.server_time,
                origin_device_id = excluded.origin_device_id,
                deleted = 1,
                deleted_at = excluded.deleted_at,
                security_profile = excluded.security_profile,
                security_version = excluded.security_version
            """.trimIndent(),
            appId, atenaId,
            connection.query(
                "SELECT contract FROM app_streams WHERE app_id = ? AND atena_id = ?", appId, atenaId
            ) { it.getString(1) } ?: "",
            revision, updatedAt, now, origin, now,
            securityProfile, securityVersion.coerceAtLeast(0)
        )
    }

    private fun load(connection: Connection, appId: String, atenaId: String): AppStreamDto? =
        connection.query(
            "SELECT app_id, atena_id, contract, revision, data, updated_at, server_time, " +
                "origin_device_id, deleted, security_profile, security_version " +
                "FROM app_streams WHERE app_id = ? AND atena_id = ?",
            appId, atenaId
        ) {
            val deleted = it.getInt("deleted") != 0
            val raw = it.getString("data")
            AppStreamDto(
                appId = it.getString("app_id") ?: "",
                atenaId = it.getString("atena_id") ?: "",
                contract = it.getString("contract") ?: "",
                revision = it.getLong("revision"),
                updatedAt = it.getLong("updated_at"),
                serverTime = it.getLong("server_time"),
                originDeviceId = it.getString("origin_device_id") ?: "",
                deleted = deleted,
                data = if (deleted || raw == null) null else parse(raw),
                securityProfile = it.getString("security_profile")
                    ?: com.openappslabs.atena.sdk.security.StreamSecurity.LEGACY,
                securityVersion = it.getInt("security_version")
            )
        }

    private fun parse(raw: String): JsonElement? =
        runCatching { Json.parseToJsonElement(raw) }.getOrNull()

    private fun ResultSet.readSummary(): AppStreamSummaryDto = AppStreamSummaryDto(
        appId = getString(1) ?: "",
        atenaId = getString(2) ?: "",
        contract = getString(3) ?: "",
        revision = getLong(4),
        updatedAt = getLong(5),
        sizeBytes = getLong(6),
        originDeviceId = getString(9) ?: "",
        deleted = getInt(7) != 0,
        serverTime = getLong(8),
        securityProfile = getString(10) ?: com.openappslabs.atena.sdk.security.StreamSecurity.LEGACY,
        securityVersion = getInt(11)
    )

    private fun ResultSet.readBlob(): AppBlobDto = AppBlobDto(
        appId = getString("app_id") ?: "",
        atenaId = getString("atena_id") ?: "",
        name = getString("name") ?: "",
        hash = getString("hash") ?: "",
        size = getLong("size"),
        contentType = getString("content_type") ?: "application/octet-stream",
        createdTime = getLong("created_time"),
        updatedTime = getLong("updated_time"),
        deleted = getInt("deleted") != 0
    )
}

