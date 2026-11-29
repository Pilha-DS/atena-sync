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

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * Brings the sync service back after a reboot (and after an update).
 *
 * The service is `specialUse`, not `dataSync`: Android 15+ refuses to start a
 * `dataSync` foreground service from `BOOT_COMPLETED`. A vendor ROM can still
 * veto the start (Oppo/OnePlus need "auto-launch" allowed), which is why the
 * failure is logged instead of crashing the receiver.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        when (intent?.action) {
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED -> runCatching {
                SyncForegroundService.start(context)
            }.onFailure {
                Log.w(TAG, "could not start sync after ${intent.action}: ${it.message}")
            }
        }
    }

    private companion object {
        const val TAG = "AtenaBoot"
    }
}
