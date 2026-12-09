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

import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals

class HistoryLimitTest {

    private fun newDatabase(): Database {
        val dir = createTempDirectory("atena-history")
        return Database(dir.resolve("atena.db")).also { it.init(null, null) }
    }

    @Test
    fun clipboardKeepsOnlyTheNewestTen() {
        val service = ClipboardService(newDatabase(), history = 10)

        repeat(15) { service.publish(ClipboardItemDto(kind = "text", text = "item $it")) }

        val kept = service.listSince(0L).items
        assertEquals(10, kept.size)
        // Sobram os 10 últimos; os 5 mais antigos foram apagados.
        assertEquals("item 5", kept.first().text)
        assertEquals("item 14", kept.last().text)
    }

    @Test
    fun notificationsKeepOnlyTheNewestTen() {
        val service = NotificationService(newDatabase(), history = 10)

        repeat(15) { service.publish(NotificationItemDto(appId = "app", title = "t$it", body = "b")) }

        val kept = service.listSince(0).items
        assertEquals(10, kept.size)
        assertEquals("t5", kept.first().title)
        assertEquals("t14", kept.last().title)
    }

    @Test
    fun trimmingAppliesWithoutWaitingForANewItem() {
        val database = newDatabase()
        // Histórico antigo, maior que o novo teto.
        ClipboardService(database, history = 20).let { wide ->
            repeat(18) { wide.publish(ClipboardItemDto(kind = "text", text = "old $it")) }
            assertEquals(18, wide.stats().items)
        }

        val narrow = ClipboardService(database, history = 10)
        narrow.trimHistory()

        assertEquals(10, narrow.stats().items)
        assertEquals("old 8", narrow.listSince(0L).items.first().text)
    }

    @Test
    fun defaultHistoryIsTen() {
        assertEquals(10, ClipboardService.DEFAULT_HISTORY)
        assertEquals(10, NotificationService.DEFAULT_HISTORY)
    }

    @Test
    fun clearingKeepsTheSequenceMonotonicSoPeersStillSeeNewItems() {
        val service = ClipboardService(newDatabase(), history = 10)
        repeat(3) { service.publish(ClipboardItemDto(kind = "text", text = "before $it")) }
        // O que um par teria como cursor depois de puxar tudo.
        val peerCursor = service.listSince(0L).items.size.toLong()

        service.clear()
        service.publish(ClipboardItemDto(kind = "text", text = "after"))

        // Se clear() voltasse a sequência para 0, o item novo cairia em seq 1,
        // abaixo do cursor do par, e nunca mais seria entregue.
        val fresh = service.listSince(peerCursor).items
        assertEquals(1, fresh.size)
        assertEquals("after", fresh.first().text)
    }
}
