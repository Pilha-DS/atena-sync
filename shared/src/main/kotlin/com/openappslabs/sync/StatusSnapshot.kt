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

fun buildStatusResponse(
    database: Database,
    orchestrator: SyncOrchestrator,
    connections: ConnectionManager,
    peers: PeerRegistry,
    config: Config,
    networkKind: () -> NetworkKind,
    modules: com.openappslabs.sync.runtime.ModuleSupervisor? = null
): StatusResponse {
    val network = networkKind()
    val hubUrl = database.hubUrl().orEmpty()
    val hubConfigured = hubUrl.isNotBlank() && !database.hubToken().isNullOrBlank()
    val activity = orchestrator.activity()
    return StatusResponse(
        deviceId = database.deviceId(),
        deviceName = config.deviceName,
        loopbackPort = config.loopbackPort,
        lanPort = config.lanPort,
        hubConfigured = hubConfigured,
        hubUrl = hubUrl,
        preferredLink = connections.preferredId(SyncOperation.JOTTER_TEXT),
        links = connections.all().map { it.toDto() },
        peers = peers.all().map {
            it.toDto(paired = it.deviceId in database.pairedDeviceIds())
        },
        apps = activity.apps().map {
            AppClientDto(
                stream = it.stream,
                deviceId = it.deviceId,
                deviceName = it.deviceName,
                lastSyncAt = it.lastSyncAt,
                lastPushed = it.lastPushed,
                lastPulled = it.lastPulled
            )
        },
        streams = activity.streams().map {
            StreamStatusDto(
                id = it.id,
                lastSyncAt = it.lastSyncAt,
                lastOk = it.lastOk,
                lastVia = it.lastVia,
                lastTarget = it.lastTarget,
                lastErrorAt = it.lastErrorAt,
                lastError = it.lastError
            )
        },
        replicas = database.replicaCounts(),
        transports = connections.policy().toDtoList(connections, hubConfigured, network),
        network = network.name.lowercase(),
        modules = modules?.statuses() ?: emptyList(),
        serverTime = System.currentTimeMillis()
    )
}
