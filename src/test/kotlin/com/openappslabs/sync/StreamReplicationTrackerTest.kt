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
import kotlin.test.assertNull
import kotlin.test.assertTrue

class StreamReplicationTrackerTest {

    @Test
    fun lanConfirmationDoesNotClearHubPendingState() {
        var now = 1_000L
        val tracker = StreamReplicationTracker(clock = { now })
        tracker.markChange()
        assertEquals(1L, tracker.generation())
        assertTrue(tracker.isDirty(StreamReplicationTracker.TARGET_LAN))
        assertTrue(tracker.isDirty(StreamReplicationTracker.TARGET_HUB))
        assertEquals(
            listOf(StreamReplicationTracker.TARGET_HUB, StreamReplicationTracker.TARGET_LAN),
            tracker.dirtyTargets()
        )

        val lanStart = tracker.beginAttempt(StreamReplicationTracker.TARGET_LAN)
        tracker.finishAttempt(StreamReplicationTracker.TARGET_LAN, lanStart, success = true)
        assertFalse(tracker.isDirty(StreamReplicationTracker.TARGET_LAN))
        assertTrue(tracker.isDirty(StreamReplicationTracker.TARGET_HUB))
        assertEquals(listOf(StreamReplicationTracker.TARGET_HUB), tracker.dirtyTargets())
    }

    @Test
    fun frequentLanChangesNeverStarveHubDelivery() {
        var now = 1_000L
        val tracker = StreamReplicationTracker(clock = { now })
        tracker.markChange() // generation 1
        val firstLan = tracker.beginAttempt(StreamReplicationTracker.TARGET_LAN)
        tracker.finishAttempt(StreamReplicationTracker.TARGET_LAN, firstLan, success = true)
        assertTrue(tracker.isDirty(StreamReplicationTracker.TARGET_HUB))
        // A never-attempted destination is due immediately.
        assertTrue(tracker.isDue(StreamReplicationTracker.TARGET_HUB, intervalMs = 60_000L))

        val firstHub = tracker.beginAttempt(StreamReplicationTracker.TARGET_HUB)
        tracker.finishAttempt(StreamReplicationTracker.TARGET_HUB, firstHub, success = true)
        assertFalse(tracker.isDirty(StreamReplicationTracker.TARGET_HUB))

        // Many LAN writes, each confirmed by the LAN pass, while the hub pass
        // is spaced by its interval.
        repeat(5) {
            now += 10_000L
            tracker.markChange()
            val lanStart = tracker.beginAttempt(StreamReplicationTracker.TARGET_LAN)
            tracker.finishAttempt(StreamReplicationTracker.TARGET_LAN, lanStart, success = true)
            assertTrue(tracker.isDirty(StreamReplicationTracker.TARGET_HUB))
            assertFalse(tracker.isDue(StreamReplicationTracker.TARGET_HUB, intervalMs = 60_000L))
        }
        now += 20_000L
        assertTrue(tracker.isDue(StreamReplicationTracker.TARGET_HUB, intervalMs = 60_000L))
        val generationBeforeHub = tracker.generation()
        val hubStart = tracker.beginAttempt(StreamReplicationTracker.TARGET_HUB)
        assertEquals(generationBeforeHub, hubStart)
        tracker.finishAttempt(StreamReplicationTracker.TARGET_HUB, hubStart, success = true)
        assertFalse(tracker.isDirty(StreamReplicationTracker.TARGET_HUB))
        assertEquals(0L, tracker.snapshot().targets[StreamReplicationTracker.TARGET_HUB]?.pendingSince)
    }

    @Test
    fun changeDuringAttemptKeepsTargetDirtyForNextRound() {
        var now = 1_000L
        val tracker = StreamReplicationTracker(clock = { now })
        tracker.markChange() // generation 1
        val started = tracker.beginAttempt(StreamReplicationTracker.TARGET_HUB)
        tracker.markChange() // generation 2 arrives mid-flight
        tracker.finishAttempt(StreamReplicationTracker.TARGET_HUB, started, success = true)

        val hub = tracker.snapshot().targets[StreamReplicationTracker.TARGET_HUB]!!
        assertEquals(1L, hub.confirmedGeneration)
        assertTrue(hub.pendingSince > 0L)
        assertTrue(tracker.isDirty(StreamReplicationTracker.TARGET_HUB))

        val next = tracker.beginAttempt(StreamReplicationTracker.TARGET_HUB)
        assertEquals(2L, next)
        tracker.finishAttempt(StreamReplicationTracker.TARGET_HUB, next, success = true)
        assertFalse(tracker.isDirty(StreamReplicationTracker.TARGET_HUB))
        assertEquals(0L, tracker.snapshot().targets[StreamReplicationTracker.TARGET_HUB]?.pendingSince)
    }

    @Test
    fun failureIncrementsAttemptsWithoutConfirmingAndBackoffGrows() {
        val tracker = StreamReplicationTracker(clock = { 5_000L })
        tracker.markChange()
        val started = tracker.beginAttempt(StreamReplicationTracker.TARGET_HUB)
        tracker.finishAttempt(StreamReplicationTracker.TARGET_HUB, started, success = false, error = "timeout")
        val failed = tracker.snapshot().targets[StreamReplicationTracker.TARGET_HUB]!!
        assertEquals(1, failed.attempts)
        assertEquals("timeout", failed.lastError)
        assertEquals(0L, failed.confirmedGeneration)
        assertTrue(tracker.isDirty(StreamReplicationTracker.TARGET_HUB))

        val second = tracker.beginAttempt(StreamReplicationTracker.TARGET_HUB)
        tracker.finishAttempt(StreamReplicationTracker.TARGET_HUB, second, success = false, error = "still down")
        val failedTwice = tracker.snapshot().targets[StreamReplicationTracker.TARGET_HUB]!!
        assertEquals(2, failedTwice.attempts)
        assertEquals("still down", failedTwice.lastError)
        assertTrue(
            StreamReplicationTracker.retryBackoffMs(3) > StreamReplicationTracker.retryBackoffMs(1)
        )

        val recovered = tracker.beginAttempt(StreamReplicationTracker.TARGET_HUB)
        tracker.finishAttempt(StreamReplicationTracker.TARGET_HUB, recovered, success = true)
        val ok = tracker.snapshot().targets[StreamReplicationTracker.TARGET_HUB]!!
        assertEquals(0, ok.attempts)
        assertNull(ok.lastError)
        assertFalse(tracker.isDirty(StreamReplicationTracker.TARGET_HUB))
    }

    @Test
    fun stateIsPersistedAndReloaded() {
        var persistedJson: String? = null
        val tracker = StreamReplicationTracker(
            clock = { 2_000L },
            persist = { persistedJson = it }
        )
        tracker.markChange()
        val started = tracker.beginAttempt(StreamReplicationTracker.TARGET_LAN)
        tracker.finishAttempt(StreamReplicationTracker.TARGET_LAN, started, success = true)
        val saved = persistedJson ?: error("persistence callback not invoked")

        val reloaded = StreamReplicationTracker(initialJson = saved, clock = { 2_000L })
        assertEquals(1L, reloaded.generation())
        assertFalse(reloaded.isDirty(StreamReplicationTracker.TARGET_LAN))
        assertTrue(reloaded.isDirty(StreamReplicationTracker.TARGET_HUB))
    }
    @Test
    fun hubFailureDoesNotUndoLanConfirmationAndRetriesHub() {
        var now = 1_000L
        val tracker = StreamReplicationTracker(clock = { now })
        tracker.markChange()

        val lanStart = tracker.beginAttempt(StreamReplicationTracker.TARGET_LAN)
        tracker.finishAttempt(StreamReplicationTracker.TARGET_LAN, lanStart, success = true)
        assertFalse(tracker.isDirty(StreamReplicationTracker.TARGET_LAN))

        val hubStart = tracker.beginAttempt(StreamReplicationTracker.TARGET_HUB)
        tracker.finishAttempt(StreamReplicationTracker.TARGET_HUB, hubStart, success = false, error = "hub_unreachable")
        assertFalse(tracker.isDirty(StreamReplicationTracker.TARGET_LAN))
        assertTrue(tracker.isDirty(StreamReplicationTracker.TARGET_HUB))
        assertEquals(listOf(StreamReplicationTracker.TARGET_HUB), tracker.dirtyTargets())

        now += StreamReplicationTracker.retryBackoffMs(1) + 1L
        assertTrue(tracker.isDue(StreamReplicationTracker.TARGET_HUB, intervalMs = 0L))
        val retry = tracker.beginAttempt(StreamReplicationTracker.TARGET_HUB)
        tracker.finishAttempt(StreamReplicationTracker.TARGET_HUB, retry, success = true)
        assertFalse(tracker.isDirty(StreamReplicationTracker.TARGET_HUB))
    }

}
