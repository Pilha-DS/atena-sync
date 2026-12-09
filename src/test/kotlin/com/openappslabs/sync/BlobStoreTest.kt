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
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class BlobStoreTest {

    private fun newStore() = BlobStore(createTempDirectory("atena-blobs"))

    @Test
    fun orphanedBlobsAreRemovedOnceTheGracePeriodIsOver() {
        val store = newStore()
        val kept = store.put("keep".toByteArray()).getOrThrow()
        val orphan = store.put("orphan".toByteArray()).getOrThrow()

        store.collect(referenced = setOf(kept), orphanGraceMs = 0L)

        assertTrue(store.exists(kept), "blob referenciado não pode ser apagado")
        assertFalse(store.exists(orphan), "órfão fora da carência deve ser apagado")
    }

    @Test
    fun freshOrphansSurviveTheGracePeriod() {
        val store = newStore()
        val kept = store.put("keep".toByteArray()).getOrThrow()
        val orphan = store.put("orphan".toByteArray()).getOrThrow()

        // Carência de 1h e o arquivo acabou de ser escrito: um par que estava
        // offline ainda pode estar puxando esse payload.
        store.collect(referenced = setOf(kept), orphanGraceMs = 60L * 60 * 1000)

        assertTrue(store.exists(kept))
        assertTrue(store.exists(orphan))
    }
}
