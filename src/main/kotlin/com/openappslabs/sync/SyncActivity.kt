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

import java.util.ArrayDeque
import java.util.concurrent.ConcurrentHashMap

/**
 * In-memory sightings of apps and remote links. Enough for the status page;
 * survives only while the daemon is up (last-sync truth also lives in the DB
 * cursors / replica counts).
 */
class SyncActivity {
    private val apps = ConcurrentHashMap<String, AppClientStatus>()
    private val streams = ConcurrentHashMap<String, StreamStatus>()
    private val historyLock = Any()
    private val history = ArrayDeque<SyncHistorySample>(HISTORY_CAP)

    fun recordApp(
        stream: String,
        deviceId: String,
        deviceName: String,
        pushed: Int,
        pulled: Int
    ) {
        val id = deviceId.ifBlank { deviceName.ifBlank { "unknown" } }
        val key = "$stream::$id"
        val now = System.currentTimeMillis()
        apps[key] = AppClientStatus(
            stream = stream,
            deviceId = id,
            deviceName = deviceName.ifBlank { id },
            lastSyncAt = now,
            lastPushed = pushed,
            lastPulled = pulled
        )
        touchStream(stream, now, ok = true)
        appendHistory(
            SyncHistorySample(
                t = now,
                stream = stream,
                ok = true,
                via = "app",
                target = deviceName.ifBlank { id },
                pushed = pushed,
                pulled = pulled
            )
        )
    }

    fun recordRemote(stream: String, via: String, target: String, ok: Boolean) {
        val now = System.currentTimeMillis()
        val current = streams[stream]
        streams[stream] = StreamStatus(
            id = stream,
            lastSyncAt = if (ok) now else (current?.lastSyncAt ?: 0L),
            lastOk = ok,
            lastVia = via,
            lastTarget = target.ifBlank { current?.lastTarget.orEmpty() },
            lastErrorAt = if (ok) (current?.lastErrorAt ?: 0L) else now
        )
        appendHistory(
            SyncHistorySample(
                t = now,
                stream = stream,
                ok = ok,
                via = via,
                target = target,
                pushed = 0,
                pulled = 0
            )
        )
    }

    fun history(limit: Int = HISTORY_CAP): List<SyncHistorySample> =
        synchronized(historyLock) {
            val n = limit.coerceIn(1, HISTORY_CAP)
            history.toList().takeLast(n)
        }

    private fun appendHistory(sample: SyncHistorySample) {
        synchronized(historyLock) {
            while (history.size >= HISTORY_CAP) history.removeFirst()
            history.addLast(sample)
        }
    }

    fun apps(): List<AppClientStatus> =
        apps.values.sortedWith(
            compareByDescending<AppClientStatus> { it.lastSyncAt }.thenBy { it.deviceName }
        )

    fun streams(): List<StreamStatus> =
        (listOf(SyncStreams.JOTTER, SyncStreams.AGENDA, SyncStreams.AGENDA_TIMERS) + streams.keys)
            .distinct()
            .sorted()
            .map { id -> streams[id] ?: StreamStatus(id = id) }

    private fun touchStream(stream: String, now: Long, ok: Boolean) {
        val current = streams[stream]
        streams[stream] = StreamStatus(
            id = stream,
            lastSyncAt = now,
            lastOk = ok,
            lastVia = current?.lastVia?.ifBlank { "app" } ?: "app",
            lastTarget = current?.lastTarget.orEmpty(),
            lastErrorAt = if (ok) (current?.lastErrorAt ?: 0L) else now
        )
    }
}

data class AppClientStatus(
    val stream: String,
    val deviceId: String,
    val deviceName: String,
    val lastSyncAt: Long,
    val lastPushed: Int,
    val lastPulled: Int
)

data class StreamStatus(
    val id: String,
    val lastSyncAt: Long = 0L,
    val lastOk: Boolean = false,
    val lastVia: String = "",
    val lastTarget: String = "",
    val lastErrorAt: Long = 0L
)

data class SyncHistorySample(
    val t: Long,
    val stream: String,
    val ok: Boolean,
    val via: String,
    val target: String,
    val pushed: Int,
    val pulled: Int
)

private const val HISTORY_CAP = 500
