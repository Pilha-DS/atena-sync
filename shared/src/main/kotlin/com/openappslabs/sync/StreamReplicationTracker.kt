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

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.concurrent.atomic.AtomicReference

/** State of one replication destination (LAN peers, hub). */
@Serializable
data class ReplicationTargetState(
    /** Generation of local replica changes last durably confirmed by this target. */
    val confirmedGeneration: Long = 0L,
    val lastAttemptAt: Long = 0L,
    val lastSuccessAt: Long = 0L,
    /** When the current local change became visible to this destination. */
    val pendingSince: Long = 0L,
    val attempts: Int = 0,
    val lastError: String? = null
) {
    fun dirty(currentGeneration: Long): Boolean = confirmedGeneration < currentGeneration
}

@Serializable
data class ReplicationTrackerSnapshot(
    val generation: Long = 0L,
    val targets: Map<String, ReplicationTargetState> = emptyMap()
)

/**
 * Per-destination replication bookkeeping shared by the Linux and Android
 * daemons.
 *
 * The old orchestrator skipped the hub whenever the LAN pass moved a stream
 * (`if (peerChanged > 0) return`). With frequent LAN edits the hub could be
 * postponed forever. Here each destination has its own confirmed generation:
 * a LAN change marks the hub dirty but never erases that pending state; the
 * hub pass runs when its interval is due regardless of what LAN did, and a
 * change arriving while the hub is converging keeps it dirty for the next
 * round.
 */
class StreamReplicationTracker(
    initialJson: String? = null,
    private val clock: () -> Long = System::currentTimeMillis,
    private val persist: (String) -> Unit = {}
) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val state = AtomicReference(load(initialJson))

    fun snapshot(): ReplicationTrackerSnapshot = state.get()

    fun generation(): Long = state.get().generation

    fun isDirty(target: String): Boolean = state.get().let { snap ->
        snap.generation > (snap.targets[target]?.confirmedGeneration ?: 0L)
    }

    fun dirtyTargets(): List<String> = state.get().let { snap ->
        // Known destinations count as dirty even before their first attempt,
        // so callers see pending work before any target state exists.
        val known = snap.targets.keys + setOf(TARGET_LAN, TARGET_HUB)
        known.filter { target ->
            (snap.targets[target]?.confirmedGeneration ?: 0L) < snap.generation
        }.sorted()
    }

    /** A local app write or an inbound change that must reach every target. */
    fun markChange() {
        val now = clock()
        state.mutate { snap ->
            val nextGen = snap.generation + 1L
            snap.copy(
                generation = nextGen,
                targets = snap.targets.mapValues { (_, target) ->
                    target.copy(pendingSince = target.pendingSince.takeIf { it > 0L } ?: now)
                }
            )
        }
        persist()
    }

    /**
     * Records the start of one attempt against [target] and returns the
     * generation that attempt is responsible for.
     */
    fun beginAttempt(target: String): Long {
        val now = clock()
        val generation = state.mutate { snap ->
            val previous = snap.targets[target] ?: ReplicationTargetState()
            val pending = previous.pendingSince.takeIf { it > 0L } ?: now
            snap.copy(
                targets = snap.targets + (target to previous.copy(
                    lastAttemptAt = now,
                    pendingSince = pending
                ))
            )
        }.generation
        persist()
        return generation
    }

    fun finishAttempt(target: String, startedGeneration: Long, success: Boolean, error: String? = null) {
        val now = clock()
        state.mutate { snap ->
            val previous = snap.targets[target] ?: ReplicationTargetState()
            val updated = if (success) {
                previous.copy(
                    confirmedGeneration = maxOf(previous.confirmedGeneration, startedGeneration),
                    lastSuccessAt = now,
                    attempts = 0,
                    lastError = null,
                    // New changes arrived during the round: stay dirty.
                    pendingSince = if (snap.generation > startedGeneration) previous.pendingSince else 0L
                )
            } else {
                previous.copy(
                    attempts = previous.attempts + 1,
                    lastError = error
                )
            }
            snap.copy(targets = snap.targets + (target to updated))
        }
        persist()
    }

    /** A destination is due when forced, never attempted, or its interval passed. */
    fun isDue(target: String, intervalMs: Long, force: Boolean = false): Boolean {
        if (force || intervalMs <= 0L) return true
        val now = clock()
        val last = state.get().targets[target]?.lastAttemptAt ?: 0L
        if (last == 0L) return true
        return now - last >= intervalMs
    }

    private fun load(raw: String?): ReplicationTrackerSnapshot {
        if (raw.isNullOrBlank()) return ReplicationTrackerSnapshot()
        return runCatching {
            json.decodeFromString(ReplicationTrackerSnapshot.serializer(), raw)
        }.getOrDefault(ReplicationTrackerSnapshot())
    }

    private fun persist() {
        runCatching { persist(json.encodeToString(state.get())) }
    }

    private inline fun AtomicReference<ReplicationTrackerSnapshot>.mutate(
        transform: (ReplicationTrackerSnapshot) -> ReplicationTrackerSnapshot
    ): ReplicationTrackerSnapshot {
        while (true) {
            val current = get()
            val next = transform(current)
            if (compareAndSet(current, next)) return next
        }
    }

    companion object {
        const val TARGET_LAN = "lan"
        const val TARGET_HUB = "hub"

        /** Retry delay grows with attempts but never postpones a due interval. */
        fun retryBackoffMs(attempts: Int): Long {
            val base = 5_000L
            val cap = 120_000L
            var delay = base
            repeat((attempts - 1).coerceIn(0, 8)) {
                delay = (delay * 2).coerceAtMost(cap)
            }
            return delay.coerceAtMost(cap)
        }
    }
}
