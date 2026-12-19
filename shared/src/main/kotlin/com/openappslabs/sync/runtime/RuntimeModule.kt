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

/**
 * A subsystem whose volatile resources (coroutines, sockets, watchers, HTTP
 * clients, discovery) are created by [start] and released by [stop].
 *
 * Persistent state belongs to the daemon core so stopping a module is always
 * safe. Both [start] and [stop] must be idempotent.
 */
interface RuntimeModule {
    val id: String
    val requires: Set<String> get() = emptySet()
    val policy: ActivationPolicy
    suspend fun start()
    suspend fun stop()
}

/** Convenience module backed by two callbacks. */
class CallbackModule(
    override val id: String,
    override val requires: Set<String> = emptySet(),
    override val policy: ActivationPolicy,
    private val startAction: suspend () -> Unit,
    private val stopAction: suspend () -> Unit
) : RuntimeModule {
    override suspend fun start() = startAction()
    override suspend fun stop() = stopAction()
}
