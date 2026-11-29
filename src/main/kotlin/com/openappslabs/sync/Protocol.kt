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

/**
 * The daemon's local names for the protocol, now delegated to the shared SDK.
 *
 * The single implementation lives in `atena-sdk-core`; these aliases keep the
 * daemon's internal call sites stable while the hub, the apps and the daemon
 * validate the same rules.
 */
internal object Identifiers {
    fun appId(value: String): Boolean = com.openappslabs.atena.sdk.Identifiers.appId(value)
    fun atenaId(value: String): Boolean = com.openappslabs.atena.sdk.Identifiers.atenaId(value)
    fun contract(value: String): Boolean = com.openappslabs.atena.sdk.Identifiers.contract(value)
    fun blobName(value: String): Boolean = com.openappslabs.atena.sdk.Identifiers.blobName(value)
}

internal fun sha256Hex(value: String): String = com.openappslabs.atena.sdk.sha256Hex(value)

internal fun sha256Hex(value: ByteArray): String = com.openappslabs.atena.sdk.sha256Hex(value)

/**
 * The convergence rule, in one place: last write wins on the app clock, ties
 * broken by the device id. Shared with the hub and the SDK so every replica
 * reaches the same winner without coordinating.
 */
internal fun streamWins(
    incomingUpdated: Long,
    incomingOrigin: String,
    storedUpdated: Long,
    storedOrigin: String
): Boolean = com.openappslabs.atena.sdk.streamWins(
    incomingUpdated, incomingOrigin, storedUpdated, storedOrigin
)
