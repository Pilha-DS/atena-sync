/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Atena Sync
 */

package com.openappslabs.sync

import android.app.Activity
import android.os.Bundle
import android.util.Log

/**
 * Invisible entry point so another Atena app (the keyboard) can bring the
 * foreground service back without showing UI.
 *
 * Android 12+ blocks `startForegroundService` from a background process; an
 * Activity start is allowed when the IME is interacting with the user, which
 * gives this process a short window to start the FGS and finish.
 */
class WakeActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        runCatching { SyncForegroundService.start(this) }
            .onFailure { Log.w(TAG, "wake failed: ${it.message}") }
        finish()
    }

    companion object {
        const val ACTION = "com.openappslabs.sync.action.WAKE"
        private const val TAG = "AtenaWake"
    }
}
