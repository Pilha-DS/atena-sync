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
import kotlinx.serialization.json.JsonPrimitive
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The local replica of the universal streams, including peer convergence. */
class AppStreamStoreTest {

    private val app = "com.fossify.calendar"
    private val atena = "atena_7f3a9c"
    private val contract = "com.fossify.calendar/events@1"

    private fun store(device: String): Pair<Database, AppStreamStore> {
        val dir = Files.createTempDirectory("atena-sync-streams")
        val database = Database(dir.resolve("sync.db"))
        database.init("pairing-token", device)
        return database to AppStreamStore(database, 8192L * 1024L) { database.deviceId() }
    }

    private fun snapshot(value: Int, updatedAt: Long, origin: String) = AppStreamPushRequest(
        contract = contract,
        updatedAt = updatedAt,
        originDeviceId = origin,
        data = JsonPrimitive(value)
    )

    @Test
    fun `push converges by updatedAt and revision`() {
        val (_, store) = store("device-a")

        val first = store.push(app, atena, snapshot(1, 1_000L, "android-1"))
        assertIs<PushOutcome.Applied>(first)
        assertEquals(1L, first.stream.revision)

        val stale = store.push(app, atena, snapshot(2, 500L, "android-2"))
        assertIs<PushOutcome.Ignored>(stale)
        assertEquals(JsonPrimitive(1), stale.stream.data)

        val newer = store.push(app, atena, snapshot(3, 2_000L, "android-2"))
        assertIs<PushOutcome.Applied>(newer)
        assertEquals(2L, newer.stream.revision)
        assertEquals(JsonPrimitive(3), newer.stream.data)
    }

    @Test
    fun `equal clocks use the origin device id as tie-break`() {
        val (_, store) = store("device-a")

        store.push(app, atena, snapshot(1, 1_000L, "device-a"))
        val higher = store.push(app, atena, snapshot(2, 1_000L, "device-b"))
        assertIs<PushOutcome.Applied>(higher)

        val lower = store.push(app, atena, snapshot(3, 1_000L, "device-a"))
        assertIs<PushOutcome.Ignored>(lower)
        assertEquals(JsonPrimitive(2), lower.stream.data)
    }

    @Test
    fun `peer snapshots apply only when they win, in both directions`() {
        val (_, a) = store("device-a")
        val (_, b) = store("device-b")

        a.push(app, atena, snapshot(10, 1_000L, "device-a"))
        val fromA = assertNotNull(a.read(app, atena))
        assertTrue(b.applyRemote(fromA))
        assertEquals(JsonPrimitive(10), b.read(app, atena)!!.data)

        // Now A receives a snapshot with the same clock but a higher origin.
        val fromB = assertNotNull(b.read(app, atena)).copy(originDeviceId = "device-c")
        assertTrue(a.applyRemote(fromB))
        assertEquals(JsonPrimitive(10), a.read(app, atena)!!.data)

        // The same snapshot applied twice is a no-op, so replicas do not
        // ping-pong: B converges to A once and then stays put.
        assertTrue(b.applyRemote(a.read(app, atena)!!))
        assertFalse(b.applyRemote(a.read(app, atena)!!))
    }

    @Test
    fun `tombstone travels and a newer push resurrects the stream`() {
        val (_, store) = store("device-a")
        store.push(app, atena, snapshot(1, 1_000L, "device-a"))

        val removed = assertNotNull(store.delete(app, atena))
        assertTrue(removed.deleted)
        assertNull(removed.data)

        val resurrected = store.push(
            app, atena,
            snapshot(2, System.currentTimeMillis() + 60_000L, "device-a")
        )
        assertIs<PushOutcome.Applied>(resurrected)
        assertFalse(resurrected.stream.deleted)
        assertEquals(JsonPrimitive(2), resurrected.stream.data)
    }

    @Test
    fun `blob metadata follows the stream and deletion is idempotent`() {
        val (_, store) = store("device-a")
        store.push(app, atena, snapshot(1, 1_000L, "device-a"))

        assertNull(store.putBlob(app, atena, "foto.txt", "hash-1", 10, "text/plain"))
        assertEquals("hash-1", store.findBlob(app, atena, "foto.txt")?.hash)
        assertTrue(store.blobReferenced("hash-1"))

        // Replacing the name returns the previous hash so the bytes can be freed.
        assertEquals(
            "hash-1",
            store.putBlob(app, atena, "foto.txt", "hash-2", 20, "text/plain")
        )
        assertFalse(store.blobReferenced("hash-1"))
        assertEquals(setOf("hash-2"), store.referencedBlobHashes())

        assertEquals("hash-2", store.deleteBlob(app, atena, "foto.txt"))
        assertNull(store.findBlob(app, atena, "foto.txt"))
        assertNull(store.deleteBlob(app, atena, "foto.txt"))
        assertTrue(store.listBlobs(app, atena).isEmpty())
        assertEquals(1, store.listBlobs(app, atena, includeDeleted = true).size)
    }

    @Test
    fun `invalid contract and oversized snapshot are rejected`() {
        val (_, store) = store("device-a")

        assertIs<PushOutcome.Invalid>(store.push(app, atena, snapshot(1, 1_000L, "a").copy(contract = "x")))
        assertNull(store.read(app, atena))

        val tiny = AppStreamStore(
            database = Database(Files.createTempDirectory("atena-sync-tiny").resolve("sync.db")).also {
                it.init("pairing-token", "device-a")
            },
            maxSnapshotBytes = 8L
        ) { "device-a" }
        val tooLarge = tiny.push(
            app, atena,
            AppStreamPushRequest(
                contract = contract,
                updatedAt = 1_000L,
                originDeviceId = "a",
                data = JsonPrimitive("mais de oito bytes")
            )
        )
        assertIs<PushOutcome.TooLarge>(tooLarge)
    }
}
