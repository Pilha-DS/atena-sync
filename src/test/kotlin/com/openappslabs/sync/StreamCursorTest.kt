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

class StreamCursorTest {

    private fun newDatabase(): Database {
        val dir = createTempDirectory("atena-cursor")
        return Database(dir.resolve("atena.db")).also { it.init(null, null) }
    }

    @Test
    fun pullCursorSurvivesAReopen() {
        val dir = createTempDirectory("atena-cursor-persist")
        val path = dir.resolve("atena.db")
        Database(path).let { database ->
            database.init(null, null)
            database.setPeerPullCursor("peer-a", 7L, SyncStreams.CLIPBOARD)
        }

        // Um restart do daemon não pode voltar o cursor para zero: isso
        // rebaixaria o histórico inteiro e reaplicaria itens no clipboard.
        val reopened = Database(path)
        reopened.init(null, null)
        assertEquals(7L, reopened.peerPullCursor("peer-a", SyncStreams.CLIPBOARD))
    }

    @Test
    fun pullCursorDoesNotResetThePushCursor() {
        val database = newDatabase()
        database.setPeerCursors("peer-a", pullCursor = 1L, pushCursor = 9L, stream = SyncStreams.CLIPBOARD)

        database.setPeerPullCursor("peer-a", 4L, SyncStreams.CLIPBOARD)

        assertEquals(4L, database.peerPullCursor("peer-a", SyncStreams.CLIPBOARD))
        assertEquals(9L, database.peerPushCursor("peer-a", SyncStreams.CLIPBOARD))
    }

    @Test
    fun streamsDoNotShareCursors() {
        val database = newDatabase()
        database.setPeerPullCursor("peer-a", 3L, SyncStreams.CLIPBOARD)
        database.setPeerPullCursor("peer-a", 12L, SyncStreams.JOTTER)

        assertEquals(3L, database.peerPullCursor("peer-a", SyncStreams.CLIPBOARD))
        assertEquals(12L, database.peerPullCursor("peer-a", SyncStreams.JOTTER))
    }
}
