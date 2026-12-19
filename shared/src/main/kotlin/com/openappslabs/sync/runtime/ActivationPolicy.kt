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

package com.openappslabs.sync.runtime

/** Lifecycle states of a module managed by [ModuleSupervisor]. */
enum class ModuleState {
    STOPPED,
    STARTING,
    STANDBY,
    ACTIVE,
    WAITING,
    STOPPING,
    FAILED
}

/**
 * What caused a module to be woken. Used as diagnostic reason and to decide
 * which on-demand modules react to a broadcast signal.
 */
enum class DemandSource {
    REQUEST,
    LOCAL_ACTIVITY,
    PEER_AVAILABLE,
    PEER_LOST,
    HUB_CONFIG_CHANGED,
    CONFIG_CHANGED,
    NETWORK_CHANGED,
    MANUAL
}

sealed interface ActivationPolicy {
    /** Always running while the process is alive. */
    data object Always : ActivationPolicy

    /** Runs once on boot (or while enabled) and releases its resources. */
    data class OneShot(val enabled: () -> Boolean = { true }) : ActivationPolicy

    /** Follows a configuration flag; starts/stops when [ModuleSupervisor.refresh] is called. */
    data class OnConfig(val enabled: () -> Boolean) : ActivationPolicy

    /**
     * Starts on demand and returns to STOPPED after [idleStopMs] without
     * activity. [warmIdleMs] is the hysteresis window where the module stays
     * warm in STANDBY before being stopped.
     */
    data class OnDemand(
        val enabled: () -> Boolean = { true },
        val sources: Set<DemandSource> = DemandSource.entries.toSet(),
        val warmIdleMs: Long = DEFAULT_WARM_IDLE_MS,
        val idleStopMs: Long = DEFAULT_IDLE_STOP_MS
    ) : ActivationPolicy {
        companion object {
            const val DEFAULT_WARM_IDLE_MS = 5_000L
            const val DEFAULT_IDLE_STOP_MS = 30_000L
        }
    }
}
