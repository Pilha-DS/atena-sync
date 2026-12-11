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
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/** The bridge from the legacy agenda replica into the universal streams. */
class LegacyAgendaImportTest {

    private val appId = "com.openappslabs.agenda"
    private val events = "events"
    private val contract = "com.openappslabs.agenda/events@1"

    private fun setup(): Pair<Database, AppStreamStore> {
        val dir = Files.createTempDirectory("atena-sync-legacy")
        val database = Database(dir.resolve("sync.db"))
        database.init("pairing-token", "daemon-1")
        return database to AppStreamStore(database, 8L * 1024L * 1024L) { database.deviceId() }
    }

    private fun Database.insertLegacyEvent(
        uuid: String,
        title: String,
        updatedTime: Long,
        deletedAt: Long? = null
    ) {
        write { connection ->
            connection.execute(
                "INSERT INTO agenda_events(uuid, title, description, location, start_time, end_time, " +
                    "is_all_day, color, created_time, updated_time, sync_seq) " +
                    "VALUES(?,?,?,?,?,?,0,'',?,?,1)",
                uuid, title, "", "", updatedTime, updatedTime, updatedTime, updatedTime
            )
            if (deletedAt != null) {
                connection.execute(
                    "INSERT INTO agenda_tombstones(uuid, deleted_at, sync_seq) VALUES(?,?,2)",
                    uuid, deletedAt
                )
            }
        }
    }

    private fun publishExisting(store: AppStreamStore) {
        store.push(
            appId,
            events,
            AppStreamPushRequest(
                contract = contract,
                updatedAt = 1_000L,
                originDeviceId = "phone-1",
                data = buildJsonObject {
                    put(
                        "events",
                        JsonArray(
                            listOf(
                                buildJsonObject {
                                    put("uuid", "keep")
                                    put("title", "Atual")
                                    put("updatedTime", 1_000L)
                                }
                            )
                        )
                    )
                    put("deletions", JsonArray(emptyList()))
                }
            )
        )
    }

    private fun snapshot(store: AppStreamStore) =
        assertNotNull(store.read(appId, events)).data!!.jsonObject

    @Test
    fun `legacy rows the stream never carried are merged, tombstones stay deletions`() {
        val (database, store) = setup()
        publishExisting(store)
        database.insertLegacyEvent("festa", "Festa jessica", 2_000L)
        database.insertLegacyEvent("bhbb", "Bhbb", 1_500L, deletedAt = 3_000L)

        LegacyAgendaImport(database, store).runOnce()

        val merged = snapshot(store)
        assertEquals(
            listOf("Atual", "Festa jessica"),
            merged.getValue("events").jsonArray.map { it.jsonObject.getValue("title").jsonPrimitive.content }
        )
        assertEquals(
            listOf("bhbb"),
            merged.getValue("deletions").jsonArray.map { it.jsonObject.getValue("uuid").jsonPrimitive.content }
        )
    }

    @Test
    fun `a row already carried by the stream is not duplicated`() {
        val (database, store) = setup()
        publishExisting(store)
        database.insertLegacyEvent("keep", "Atual", 1_000L)

        LegacyAgendaImport(database, store).runOnce()

        assertEquals(1, snapshot(store).getValue("events").jsonArray.size)
    }

    @Test
    fun `the import runs once so a later deletion is not resurrected`() {
        val (database, store) = setup()
        publishExisting(store)
        database.insertLegacyEvent("kinio", "kinio", 2_000L)
        LegacyAgendaImport(database, store).runOnce()
        val revision = store.read(appId, events)!!.revision

        // The app deletes the event and publishes; the stale legacy row is
        // still there, but the flag keeps it from coming back.
        val winner = assertNotNull(store.read(appId, events))
        store.push(
            appId,
            events,
            AppStreamPushRequest(
                contract = contract,
                updatedAt = System.currentTimeMillis() + 60_000L,
                originDeviceId = "phone-1",
                data = buildJsonObject {
                    put("events", JsonArray(emptyList()))
                    put(
                        "deletions",
                        JsonArray(
                            listOf(
                                buildJsonObject {
                                    put("uuid", "kinio")
                                    put("deletedAt", System.currentTimeMillis() + 60_000L)
                                }
                            )
                        )
                    )
                }
            )
        )
        LegacyAgendaImport(database, store).runOnce()

        val after = snapshot(store)
        assertEquals(0, after.getValue("events").jsonArray.size)
        assertEquals(revision + 1, store.read(appId, events)!!.revision)
        assertEquals(winner.revision, revision)
    }
}
