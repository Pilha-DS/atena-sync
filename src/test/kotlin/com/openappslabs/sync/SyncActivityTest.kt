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

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SyncActivityTest {

    private fun stream(activity: SyncActivity, id: String): StreamStatus =
        activity.streams().first { it.id == id }

    @Test
    fun aFailureInOneStreamDoesNotTouchTheOthers() {
        val activity = SyncActivity()
        activity.recordRemote(SyncStreams.JOTTER, "lan", "notebook", ok = true)
        activity.recordRemote(SyncStreams.AGENDA, "hub_wifi", "https://hub", ok = false, error = "HTTP 502")

        assertTrue(stream(activity, SyncStreams.JOTTER).lastOk)
        assertEquals("", stream(activity, SyncStreams.JOTTER).lastError)
        assertFalse(stream(activity, SyncStreams.AGENDA).lastOk)
        assertEquals("HTTP 502", stream(activity, SyncStreams.AGENDA).lastError)
    }

    @Test
    fun theFailureTextSurvivesTheNextSuccess() {
        val activity = SyncActivity()
        activity.recordRemote(SyncStreams.JOTTER, "hub_wifi", "https://hub", ok = false, error = "timeout")
        activity.recordRemote(SyncStreams.JOTTER, "lan", "notebook", ok = true)

        val status = stream(activity, SyncStreams.JOTTER)
        assertTrue(status.lastOk)
        // O motivo do erro anterior continua visível para diagnóstico.
        assertEquals("timeout", status.lastError)
        assertTrue(status.lastErrorAt > 0L)
    }

    @Test
    fun aFailureWithoutAMessageStillExplainsItself() {
        val activity = SyncActivity()
        activity.recordRemote(SyncStreams.JOTTER, "hub_wifi", "https://hub", ok = false, error = null)

        assertFalse(stream(activity, SyncStreams.JOTTER).lastOk)
        assertEquals("falha sem detalhe", stream(activity, SyncStreams.JOTTER).lastError)
    }

    @Test
    fun theMessageIsFlattenedToASingleLine() {
        val activity = SyncActivity()
        activity.recordRemote(
            SyncStreams.JOTTER,
            "hub_wifi",
            "https://hub",
            ok = false,
            error = "request failed\n  after 15000 ms\n"
        )

        assertEquals("request failed after 15000 ms", stream(activity, SyncStreams.JOTTER).lastError)
    }

    @Test
    fun theMessageIsCapped() {
        val activity = SyncActivity()
        activity.recordRemote(
            SyncStreams.JOTTER,
            "hub_wifi",
            "https://hub",
            ok = false,
            error = "x".repeat(1_000)
        )

        assertEquals(240, stream(activity, SyncStreams.JOTTER).lastError.length)
    }
}
