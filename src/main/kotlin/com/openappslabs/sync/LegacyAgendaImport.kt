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

import com.openappslabs.atena.sdk.model.AppStreamPushRequest
import com.openappslabs.atena.sdk.store.PushOutcome
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import org.slf4j.LoggerFactory

/**
 * One-time bridge from the legacy agenda relay replica into the universal
 * streams (Atena Protocol v1).
 *
 * The legacy channel (`/api/v1/tools/agenda/sync`) kept its own rows in
 * `agenda_events` / `agenda_timers`. When the apps switched to publishing the
 * stream snapshots themselves, that replica stopped being read: an event that
 * only ever existed there was never published again and disappeared from every
 * device. This merges those rows into the snapshot the stream already has —
 * minus what carries a tombstone — and records a flag so a later start does
 * not resurrect an event deleted after the switch.
 *
 * It runs before the peer loop, so the union is what the first convergence
 * exchanges; the apps then pull it with the normal LWW rules.
 */
class LegacyAgendaImport(
    private val database: Database,
    private val store: AppStreamStore
) {
    private val log = LoggerFactory.getLogger(LegacyAgendaImport::class.java)

    fun runOnce() {
        if (alreadyRan()) return
        val imported = runCatching { merge() }
            .onFailure { log.warn("legacy agenda import postponed: {}", it.message) }
            .getOrNull() ?: return
        markDone()
        if (imported > 0) log.info("legacy agenda import: {} rows merged into the streams", imported)
    }

    private fun merge(): Int {
        val events = mergeStream(
            appId = APP_ID,
            atenaId = EVENTS_ID,
            contract = EVENTS_CONTRACT,
            rows = database.read { connection ->
                connection.queryList(
                    "SELECT uuid, title, description, location, start_time, end_time, is_all_day, " +
                        "color, created_time, updated_time FROM agenda_events"
                ) { result ->
                    LegacyRow(
                        uuid = result.getString("uuid").orEmpty(),
                        updatedTime = result.getLong("updated_time"),
                        body = buildJsonObject {
                            put("uuid", result.getString("uuid").orEmpty())
                            put("title", result.getString("title").orEmpty())
                            put("description", result.getString("description").orEmpty())
                            put("location", result.getString("location").orEmpty())
                            put("startTime", result.getLong("start_time"))
                            put("endTime", result.getLong("end_time"))
                            put("allDay", result.getInt("is_all_day") != 0)
                            put("color", result.getString("color").orEmpty())
                            put("createdTime", result.getLong("created_time"))
                            put("updatedTime", result.getLong("updated_time"))
                        }
                    )
                }
            },
            tombstones = database.read { connection ->
                connection.queryList("SELECT uuid, deleted_at FROM agenda_tombstones") {
                    it.getString(1).orEmpty() to it.getLong(2)
                }
            }
        )
        val timers = mergeStream(
            appId = APP_ID,
            atenaId = TIMERS_ID,
            contract = TIMERS_CONTRACT,
            rows = database.read { connection ->
                connection.queryList(
                    "SELECT uuid, title, end_time, created_time, updated_time FROM agenda_timers"
                ) { result ->
                    LegacyRow(
                        uuid = result.getString("uuid").orEmpty(),
                        updatedTime = result.getLong("updated_time"),
                        body = buildJsonObject {
                            put("uuid", result.getString("uuid").orEmpty())
                            put("title", result.getString("title").orEmpty())
                            put("endTime", result.getLong("end_time"))
                            put("createdTime", result.getLong("created_time"))
                            put("updatedTime", result.getLong("updated_time"))
                        }
                    )
                }
            },
            tombstones = database.read { connection ->
                connection.queryList("SELECT uuid, deleted_at FROM agenda_timer_tombstones") {
                    it.getString(1).orEmpty() to it.getLong(2)
                }
            }
        )
        return events + timers
    }

    /**
     * Adds the legacy rows the current snapshot does not carry. A row deleted
     * after its last edit is a deletion, not an event, and goes into the
     * snapshot's `deletions` so it keeps travelling; an event the snapshot
     * already holds with a newer clock is a resurrection and wins.
     */
    private fun mergeStream(
        appId: String,
        atenaId: String,
        contract: String,
        rows: List<LegacyRow>,
        tombstones: List<Pair<String, Long>>
    ): Int {
        if (rows.isEmpty() && tombstones.isEmpty()) return 0
        val current = store.read(appId, atenaId)
        val currentData = current?.data as? JsonObject
        val existingEvents = (currentData?.get("events") as? JsonArray)?.toList().orEmpty()
        val existingDeletions = (currentData?.get("deletions") as? JsonArray)?.toList().orEmpty()

        val eventClock = existingEvents.associate { element ->
            val objectValue = element as? JsonObject
            val uuid = objectValue?.get("uuid")?.let(::string).orEmpty()
            uuid to (objectValue?.get("updatedTime")?.let(::long) ?: 0L)
        }.filterKeys { it.isNotBlank() }.toMutableMap()
        val deletionClock = existingDeletions.associate { element ->
            val objectValue = element as? JsonObject
            val uuid = objectValue?.get("uuid")?.let(::string).orEmpty()
            uuid to (objectValue?.get("deletedAt")?.let(::long) ?: 0L)
        }.filterKeys { it.isNotBlank() }.toMutableMap()

        val events = existingEvents.toMutableList()
        val legacyDeleted = tombstones.toMap()
        var added = 0

        for (row in rows) {
            val uuid = row.uuid.trim()
            if (uuid.isEmpty() || uuid in eventClock) continue
            val deletedAt = legacyDeleted[uuid] ?: deletionClock[uuid]
            if (deletedAt != null && deletedAt >= row.updatedTime) {
                if ((deletionClock[uuid] ?: 0L) < deletedAt) {
                    deletionClock[uuid] = deletedAt
                    added++
                }
                continue
            }
            events += row.body
            eventClock[uuid] = row.updatedTime
            added++
        }

        for ((uuid, deletedAt) in tombstones) {
            if (uuid.isBlank()) continue
            val eventUpdatedTime = eventClock[uuid]
            // An event newer than its tombstone was recreated after the
            // deletion; the snapshot already carries the resurrection.
            if (eventUpdatedTime != null && eventUpdatedTime >= deletedAt) continue
            if ((deletionClock[uuid] ?: 0L) < deletedAt) {
                deletionClock[uuid] = deletedAt
                added++
            }
        }
        if (added == 0) return 0

        val deletions = deletionClock.map { (uuid, deletedAt) ->
            buildJsonObject {
                put("uuid", uuid)
                put("deletedAt", deletedAt)
            }
        }
        val snapshot = buildJsonObject {
            put("events", JsonArray(events))
            put("deletions", JsonArray(deletions))
        }
        val outcome = store.push(
            appId,
            atenaId,
            AppStreamPushRequest(
                contract = current?.contract?.takeIf { it.isNotBlank() } ?: contract,
                updatedAt = maxOf(System.currentTimeMillis(), (current?.updatedAt ?: 0L) + 1),
                originDeviceId = database.deviceId(),
                data = snapshot
            )
        )
        if (outcome !is PushOutcome.Applied) {
            log.debug("legacy import of {}/{} not stored: {}", appId, atenaId, outcome)
            return 0
        }
        return added
    }

    private fun alreadyRan(): Boolean = database.read { connection ->
        connection.query("SELECT value FROM meta WHERE key = ?", KEY_FLAG) { it.getString(1) } == "1"
    }

    private fun markDone() {
        database.write { connection ->
            connection.execute(
                "INSERT INTO meta(key, value) VALUES(?, ?) " +
                    "ON CONFLICT(key) DO UPDATE SET value = excluded.value",
                KEY_FLAG, "1"
            )
        }
    }

    private fun string(element: JsonElement): String =
        runCatching { (element as JsonPrimitive).content }.getOrDefault("")

    private fun long(element: JsonElement): Long =
        runCatching { (element as JsonPrimitive).long }.getOrDefault(0L)

    private data class LegacyRow(val uuid: String, val updatedTime: Long, val body: JsonObject)

    private companion object {
        const val APP_ID = "com.openappslabs.agenda"
        const val EVENTS_ID = "events"
        const val TIMERS_ID = "timers"
        const val EVENTS_CONTRACT = "com.openappslabs.agenda/events@1"
        const val TIMERS_CONTRACT = "com.openappslabs.agenda/timers@1"
        const val KEY_FLAG = "legacy_agenda_stream_import"
    }
}
