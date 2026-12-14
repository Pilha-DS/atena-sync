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
 * The daemon's peer loop, now the SDK's replication with the daemon's
 * [SyncActivity] wired into it.
 *
 * The convergence algorithm lives in `atena-sdk-core`, so the embedded mode of
 * an app and the daemon run literally the same code; only the transport and
 * the activity sink are local to the daemon.
 */
class AppReplication(
    peers: PeerSource,
    store: AppStreamStore,
    transports: List<AppTransport>,
    activity: SyncActivity? = null,
    networkGate: com.openappslabs.atena.sdk.network.NetworkGate? = null
) {
    private val replication = com.openappslabs.atena.sdk.replication.AppReplication(
        peers = peers,
        store = store,
        transports = transports,
        networkGate = networkGate,
        activity = { moved ->
            activity?.recordApp(
                stream = "app:${moved.appId}/${moved.atenaId}",
                deviceId = moved.peer.deviceId,
                deviceName = "${moved.peer.deviceName} (${moved.transportId})",
                pushed = if (moved.pushed) 1 else 0,
                pulled = if (moved.pushed) 0 else 1
            )
        }
    )

    /** One full exchange with every reachable peer; returns streams changed. */
    suspend fun converge(): Int = replication.converge()
}
