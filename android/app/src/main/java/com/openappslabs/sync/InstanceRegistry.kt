/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Atena Sync
 */

package com.openappslabs.sync

import android.database.sqlite.SQLiteDatabase
import java.util.UUID

/**
 * Persistent local instances + marker index. Remote peer instances are ephemeral
 * (refreshed via LAN advertise / discover) and live in memory only.
 */
class InstanceRegistry(
    private val database: Database,
    private val events: EventBus
) {
    private val remoteLock = Any()
    private val remoteByDevice = LinkedHashMap<String, MutableList<InstanceDto>>()

    fun register(request: RegisterInstanceRequest): InstanceDto {
        val id = request.instanceId.trim().ifBlank { UUID.randomUUID().toString() }
        val name = request.name.trim().ifBlank { id }
        val markers = normalizeMarkers(request.markers)
        val now = System.currentTimeMillis()
        val deviceId = database.deviceId()
        database.write { connection ->
            connection.execute(
                """
                INSERT INTO instances(instance_id, name, enabled, created_at, updated_at)
                VALUES(?,?,?,?,?)
                ON CONFLICT(instance_id) DO UPDATE SET
                    name = excluded.name,
                    enabled = excluded.enabled,
                    updated_at = excluded.updated_at
                """.trimIndent(),
                id, name, if (request.enabled) 1 else 0, now, now
            )
            connection.execute("DELETE FROM instance_markers WHERE instance_id = ?", id)
            for (marker in markers) {
                connection.execute(
                    "INSERT INTO instance_markers(instance_id, marker) VALUES(?,?)",
                    id, marker
                )
            }
        }
        val dto = get(id) ?: InstanceDto(
            instanceId = id,
            name = name,
            markers = markers,
            enabled = request.enabled,
            deviceId = deviceId,
            createdAt = now,
            updatedAt = now
        )
        events.emitInstance(BusEventTypes.INSTANCE_REGISTERED, dto)
        events.emitInstance(BusEventTypes.MARKERS_UPDATED, dto)
        return dto
    }

    fun setMarkers(instanceId: String, markers: List<String>): InstanceDto? {
        val id = instanceId.trim()
        if (id.isEmpty()) return null
        val normalized = normalizeMarkers(markers)
        val now = System.currentTimeMillis()
        val ok = database.write { connection ->
            val exists = connection.query(
                "SELECT 1 FROM instances WHERE instance_id = ?", id
            ) { it.getInt(1) } != null
            if (!exists) return@write false
            connection.execute(
                "UPDATE instances SET updated_at = ? WHERE instance_id = ?",
                now, id
            )
            connection.execute("DELETE FROM instance_markers WHERE instance_id = ?", id)
            for (marker in normalized) {
                connection.execute(
                    "INSERT INTO instance_markers(instance_id, marker) VALUES(?,?)",
                    id, marker
                )
            }
            true
        }
        if (!ok) return null
        val dto = get(id) ?: return null
        events.emitInstance(BusEventTypes.MARKERS_UPDATED, dto)
        return dto
    }

    fun remove(instanceId: String): Boolean {
        val id = instanceId.trim()
        if (id.isEmpty()) return false
        val existing = get(id) ?: return false
        database.write { connection ->
            connection.execute("DELETE FROM instance_markers WHERE instance_id = ?", id)
            connection.execute("DELETE FROM instances WHERE instance_id = ?", id)
        }
        events.emitInstance(BusEventTypes.INSTANCE_REMOVED, existing)
        return true
    }

    fun get(instanceId: String): InstanceDto? {
        val id = instanceId.trim()
        if (id.isEmpty()) return null
        return database.read { connection -> loadOne(connection, id) }
    }

    fun listLocal(enabledOnly: Boolean = false): List<InstanceDto> =
        database.read { connection ->
            val sql = if (enabledOnly) {
                "SELECT instance_id FROM instances WHERE enabled = 1 ORDER BY name"
            } else {
                "SELECT instance_id FROM instances ORDER BY name"
            }
            connection.queryList(sql) { it.getString(1) }
                .mapNotNull { loadOne(connection, it) }
        }

    fun discover(
        marker: String = "",
        deviceId: String = "",
        instanceId: String = "",
        includeRemote: Boolean = true
    ): List<InstanceDto> {
        val markerNorm = marker.trim().lowercase()
        val deviceNorm = deviceId.trim()
        val instanceNorm = instanceId.trim()
        val local = listLocal(enabledOnly = true).filter {
            matches(it, markerNorm, deviceNorm, instanceNorm)
        }
        if (!includeRemote) return local
        val remote = synchronized(remoteLock) {
            remoteByDevice.values.flatten().filter {
                matches(it, markerNorm, deviceNorm, instanceNorm)
            }
        }
        return local + remote
    }

    fun putRemote(deviceId: String, instances: List<InstanceDto>) {
        val id = deviceId.trim()
        if (id.isEmpty() || id == database.deviceId()) return
        val previous = synchronized(remoteLock) {
            remoteByDevice.put(id, instances.toMutableList()) ?: emptyList()
        }
        val prevIds = previous.map { it.instanceId }.toSet()
        val nextIds = instances.map { it.instanceId }.toSet()
        for (inst in instances) {
            if (inst.instanceId !in prevIds) {
                events.emitInstance(BusEventTypes.INSTANCE_AVAILABLE, inst)
            }
        }
        for (inst in previous) {
            if (inst.instanceId !in nextIds) {
                events.emitInstance(BusEventTypes.INSTANCE_UNAVAILABLE, inst)
            }
        }
    }

    fun clearRemote(deviceId: String) {
        val removed = synchronized(remoteLock) {
            remoteByDevice.remove(deviceId.trim()).orEmpty()
        }
        for (inst in removed) {
            events.emitInstance(BusEventTypes.INSTANCE_UNAVAILABLE, inst)
        }
    }

    private fun matches(
        dto: InstanceDto,
        marker: String,
        deviceId: String,
        instanceId: String
    ): Boolean {
        if (instanceId.isNotEmpty() && dto.instanceId != instanceId) return false
        if (deviceId.isNotEmpty() && dto.deviceId != deviceId) return false
        if (marker.isNotEmpty() && dto.markers.none { it.equals(marker, ignoreCase = true) }) {
            return false
        }
        return true
    }

    private fun loadOne(connection: SQLiteDatabase, id: String): InstanceDto? {
        val row = connection.query(
            "SELECT instance_id, name, enabled, created_at, updated_at FROM instances WHERE instance_id = ?",
            id
        ) {
            arrayOf(
                it.getString(1),
                it.getString(2),
                it.getInt(3),
                it.getLong(4),
                it.getLong(5)
            )
        } ?: return null
        val markers = connection.queryList(
            "SELECT marker FROM instance_markers WHERE instance_id = ? ORDER BY marker",
            id
        ) { it.getString(1).orEmpty() }
        return InstanceDto(
            instanceId = row[0] as String,
            name = row[1] as String,
            markers = markers,
            enabled = (row[2] as Int) != 0,
            deviceId = database.deviceId(),
            createdAt = row[3] as Long,
            updatedAt = row[4] as Long
        )
    }

    companion object {
        fun normalizeMarkers(markers: List<String>): List<String> =
            markers.map { it.trim().lowercase() }
                .filter { it.isNotEmpty() }
                .distinct()
                .sorted()
    }
}
