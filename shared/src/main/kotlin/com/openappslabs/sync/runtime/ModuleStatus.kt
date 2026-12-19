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

import kotlinx.serialization.Serializable

/** Public snapshot of one module, returned by `GET /v1/modules`. */
@Serializable
data class ModuleStatusDto(
    val id: String = "",
    val state: String = ModuleState.STOPPED.name,
    val policy: String = "",
    val enabled: Boolean = true,
    val reason: String = "",
    val lastActivatedAt: Long = 0L,
    val lastUsedAt: Long = 0L,
    val activations: Int = 0,
    val inFlight: Int = 0,
    val holds: Int = 0,
    val lastError: String = ""
)

@Serializable
data class ModulesResponse(
    val modules: List<ModuleStatusDto> = emptyList()
)
