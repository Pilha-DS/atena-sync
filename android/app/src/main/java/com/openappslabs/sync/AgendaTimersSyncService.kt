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

import org.slf4j.LoggerFactory
import android.database.sqlite.SQLiteDatabase

/** LWW merge for quick timers relay replica (same rules as Atena Hub). */
class AgendaTimersSyncService(private val database: Database) {

    private val log = LoggerFactory.getLogger(AgendaTimersSyncService::class.java)

    fun sync(request: AgendaTimerSyncRequest): AgendaTimerSyncResponse = database.write { connection ->
        val sequence = Sequence(connection)
        val applied = applyTimers(connection, request.timers, sequence)
        val deletedApplied = applyDeletions(connection, request.deletions, sequence)
        val maxSeq = sequence.current()
        sequence.persist()

        val response = AgendaTimerSyncResponse(
            cursor = maxSeq,
            serverTime = System.currentTimeMillis(),
            timers = connection.queryList(
                "$SELECT_TIMER WHERE sync_seq > ? AND sync_seq <= ? ORDER BY sync_seq",
                request.cursor, maxSeq
            ) { it.readTimer() },
            deletions = connection.queryList(
                "SELECT uuid, deleted_at FROM agenda_timer_tombstones " +
                    "WHERE sync_seq > ? AND sync_seq <= ? ORDER BY sync_seq",
                request.cursor, maxSeq
            ) { AgendaTimerDeletionDto(uuid = it.getString(1), deletedAt = it.getLong(2)) }
        )

        if (request.timers.isNotEmpty() || request.deletions.isNotEmpty()) {
            log.info(
                "agenda timers sync in: {} timers ({} applied), {} deletions ({} applied) -> cursor {}",
                request.timers.size, applied, request.deletions.size, deletedApplied, response.cursor
            )
        }
        response
    }

    fun changesSince(cursor: Long): AgendaTimerSyncRequest = database.read { connection ->
        val maxSeq = connection.query(
            "SELECT value FROM meta WHERE key = ?", Database.KEY_AGENDA_TIMERS_SEQ
        ) { it.getString(1)?.toLongOrNull() ?: 0L } ?: 0L
        AgendaTimerSyncRequest(
            cursor = cursor,
            deviceId = database.deviceId(),
            timers = connection.queryList(
                "$SELECT_TIMER WHERE sync_seq > ? AND sync_seq <= ? ORDER BY sync_seq",
                cursor, maxSeq
            ) { it.readTimer() },
            deletions = connection.queryList(
                "SELECT uuid, deleted_at FROM agenda_timer_tombstones " +
                    "WHERE sync_seq > ? AND sync_seq <= ? ORDER BY sync_seq",
                cursor, maxSeq
            ) { AgendaTimerDeletionDto(uuid = it.getString(1), deletedAt = it.getLong(2)) }
        )
    }

    fun currentSeq(): Long = database.read { connection ->
        connection.query("SELECT value FROM meta WHERE key = ?", Database.KEY_AGENDA_TIMERS_SEQ) {
            it.getString(1)?.toLongOrNull() ?: 0L
        } ?: 0L
    }

    private fun applyTimers(
        connection: SQLiteDatabase,
        timers: List<AgendaTimerDto>,
        sequence: Sequence
    ): Int {
        var applied = 0
        for (timer in timers) {
            val uuid = timer.uuid.trim()
            if (uuid.isEmpty() || timer.endTime <= 0L) continue

            val updatedTime = timer.updatedTime.coerceAtLeast(0L)
            val storedUpdatedTime = connection.query(
                "SELECT updated_time FROM agenda_timers WHERE uuid = ?", uuid
            ) { it.getLong(1) }
            val tombstoneAt = connection.query(
                "SELECT deleted_at FROM agenda_timer_tombstones WHERE uuid = ?", uuid
            ) { it.getLong(1) }

            if (storedUpdatedTime == null) {
                if (tombstoneAt != null && tombstoneAt >= updatedTime) continue
                if (tombstoneAt != null) {
                    connection.execute("DELETE FROM agenda_timer_tombstones WHERE uuid = ?", uuid)
                }
                connection.execute(
                    "INSERT INTO agenda_timers(uuid, title, end_time, created_time, " +
                        "updated_time, sync_seq) VALUES(?,?,?,?,?,?)",
                    uuid, timer.title.take(MAX_TITLE), timer.endTime,
                    timer.createdTime.coerceAtLeast(0L), updatedTime, sequence.next()
                )
                applied++
            } else if (updatedTime > storedUpdatedTime) {
                connection.execute(
                    "UPDATE agenda_timers SET title = ?, end_time = ?, created_time = ?, " +
                        "updated_time = ?, sync_seq = ? WHERE uuid = ?",
                    timer.title.take(MAX_TITLE), timer.endTime,
                    minOf(
                        timer.createdTime.coerceAtLeast(0L),
                        storedCreatedTime(connection, uuid) ?: Long.MAX_VALUE
                    ),
                    updatedTime, sequence.next(), uuid
                )
                applied++
            }
        }
        return applied
    }

    private fun storedCreatedTime(connection: SQLiteDatabase, uuid: String): Long? =
        connection.query("SELECT created_time FROM agenda_timers WHERE uuid = ?", uuid) {
            it.getLong(1)
        }

    private fun applyDeletions(
        connection: SQLiteDatabase,
        deletions: List<AgendaTimerDeletionDto>,
        sequence: Sequence
    ): Int {
        var applied = 0
        for (deletion in deletions) {
            val uuid = deletion.uuid.trim()
            if (uuid.isEmpty()) continue
            val deletedAt = deletion.deletedAt.coerceAtLeast(0L)

            val timerUpdatedTime = connection.query(
                "SELECT updated_time FROM agenda_timers WHERE uuid = ?", uuid
            ) { it.getLong(1) }
            if (timerUpdatedTime != null && deletedAt < timerUpdatedTime) continue

            if (timerUpdatedTime != null) {
                connection.execute("DELETE FROM agenda_timers WHERE uuid = ?", uuid)
            }

            val storedDeletedAt = connection.query(
                "SELECT deleted_at FROM agenda_timer_tombstones WHERE uuid = ?", uuid
            ) { it.getLong(1) }
            if (storedDeletedAt == null || deletedAt > storedDeletedAt) {
                connection.execute(
                    "INSERT INTO agenda_timer_tombstones(uuid, deleted_at, sync_seq) VALUES(?,?,?) " +
                        "ON CONFLICT(uuid) DO UPDATE SET deleted_at = excluded.deleted_at, " +
                        "sync_seq = excluded.sync_seq",
                    uuid, deletedAt, sequence.next()
                )
                applied++
            }
        }
        return applied
    }

    private class Sequence(private val connection: SQLiteDatabase) {
        private val initial = connection.query(
            "SELECT value FROM meta WHERE key = ?", Database.KEY_AGENDA_TIMERS_SEQ
        ) { it.getString(1)?.toLongOrNull() ?: 0L } ?: 0L

        private var last = initial

        fun next(): Long {
            last += 1
            return last
        }

        fun current(): Long = last

        fun persist() {
            if (last == initial) return
            connection.execute(
                "INSERT INTO meta(key, value) VALUES(?, ?) " +
                    "ON CONFLICT(key) DO UPDATE SET value = excluded.value",
                Database.KEY_AGENDA_TIMERS_SEQ, last.toString()
            )
        }
    }

    private fun Row.readTimer(): AgendaTimerDto = AgendaTimerDto(
        uuid = getString("uuid"),
        title = getString("title") ?: "",
        endTime = getLong("end_time"),
        createdTime = getLong("created_time"),
        updatedTime = getLong("updated_time")
    )

    private companion object {
        const val SELECT_TIMER =
            "SELECT uuid, title, end_time, created_time, updated_time FROM agenda_timers"
        const val MAX_TITLE = 512
    }
}
