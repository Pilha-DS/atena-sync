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

import java.nio.file.Files
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class ClipboardServiceTest {

    private fun newService(maxBytes: Long = ClipboardService.DEFAULT_MAX_BYTES): Pair<ClipboardService, Database> {
        val dir = createTempDirectory("atena-clip")
        val database = Database(dir.resolve("atena.db"))
        database.init(null, null)
        val blobs = BlobStore(dir)
        return ClipboardService(database, blobs, maxBytes = maxBytes) to database
    }

    @Test
    fun kindIsInferredWhenClientOmitsIt() {
        assertEquals("text", ClipboardService.normalizeKind("", "hello", ""))
        assertEquals("image", ClipboardService.normalizeKind("", "", "a".repeat(64)))
        assertEquals("files", ClipboardService.normalizeKind("files", "", ""))
        assertEquals("image", ClipboardService.normalizeKind("IMAGE", "", ""))
    }

    @Test
    fun sameContentDoesNotRepeat() {
        val (service, _) = newService()
        val first = service.publish(ClipboardItemDto(kind = "text", text = "hello"))
        val second = service.publish(ClipboardItemDto(kind = "text", text = "hello"))

        assertTrue(first.stored)
        // Same payload right after the first is the apply echo, not news.
        assertFalse(second.stored)
        assertEquals(1, service.stats().items)
    }

    @Test
    fun cursorOnlyReturnsNewItems() {
        val (service, _) = newService()
        service.publish(ClipboardItemDto(kind = "text", text = "one"))
        service.publish(ClipboardItemDto(kind = "text", text = "two"))

        val all = service.listSince(0L)
        assertEquals(listOf("one", "two"), all.items.map { it.text })
        assertTrue(all.nextSince > 0)

        val tail = service.listSince(all.nextSince)
        assertTrue(tail.items.isEmpty())
    }

    @Test
    fun payloadAboveLimitKeepsOnlyMetadata() {
        val (service, _) = newService(maxBytes = 4)
        val response = service.publish(
            ClipboardItemDto(kind = "text", text = "way too long", sizeBytes = 11)
        )

        assertTrue(response.stored)
        assertTrue(response.item.skipped)
        assertEquals("", response.item.blobId)
        assertTrue(service.stats().paused.not())
    }

    @Test
    fun pauseIsGlobalAndStopsTheWatcher() {
        val (service, _) = newService()
        assertFalse(service.isPaused())
        service.setPaused(true)
        assertTrue(service.isPaused())
        assertTrue(service.listSince(0L).paused)
    }

    @Test
    fun blobIsContentAddressedAndDeduplicated() {
        val dir = createTempDirectory("atena-blob")
        val store = BlobStore(dir)
        val bytes = "atena".toByteArray()

        val id = store.put(bytes).getOrThrow()
        val again = store.put(bytes).getOrThrow()

        assertEquals(id, again)
        assertEquals(64, id.length)
        assertNotNull(store.path(id))
        assertEquals(1, Files.list(store.dir).use { it.toList().size })
        assertTrue(store.put(bytes, "f".repeat(64)).isFailure)
    }
}
