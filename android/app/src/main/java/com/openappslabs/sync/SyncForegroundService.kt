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

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.core.app.NotificationCompat
import java.util.concurrent.atomic.AtomicBoolean

class SyncForegroundService : Service() {

    private var server: AndroidServer? = null
    private val handler = Handler(Looper.getMainLooper())
    private val restarting = AtomicBoolean(false)
    private var startAttempts = 0

    @Volatile
    private var destroyed = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        startForeground(NOTIFICATION_ID, buildNotification())
        when {
            intent?.action == ACTION_RESTART -> restartServer()
            server == null && !restarting.get() -> startServer()
        }
        return START_STICKY
    }

    private fun startServer() {
        if (server != null) return
        try {
            server = AndroidServer(applicationContext).also { it.start() }
            activeServer = server
            startAttempts = 0
        } catch (error: Throwable) {
            android.util.Log.e("AtenaSyncAndroid", "failed to start server", error)
            // Keep the foreground service (and the activity process) alive so
            // the UI can show the failure instead of the app vanishing.
            server = null
            activeServer = null
            // A port or NSD slot can stay busy for a moment after a restart;
            // retry a few times instead of leaving the daemon dead.
            if (!destroyed && startAttempts < MAX_START_ATTEMPTS) {
                startAttempts++
                handler.postDelayed({
                    if (!destroyed && !restarting.get() && server == null) startServer()
                }, RETRY_DELAY_MS * startAttempts)
            }
        }
    }

    /**
     * Closes the current server and opens a new one. `AndroidServer.close()`
     * stops two Ktor engines and NSD, so it runs off the main thread; the new
     * instance is built back on the main thread, like the first boot.
     */
    private fun restartServer() {
        if (!restarting.compareAndSet(false, true)) return
        val previous = server
        server = null
        if (activeServer === previous) activeServer = null
        Thread({
            runCatching { previous?.close() }
            handler.post {
                if (!destroyed) startServer()
                restarting.set(false)
            }
        }, "atena-sync-restart").start()
    }

    override fun onDestroy() {
        destroyed = true
        handler.removeCallbacksAndMessages(null)
        restarting.set(false)
        server?.close()
        if (activeServer === server) activeServer = null
        server = null
        super.onDestroy()
    }

    private fun buildNotification(): Notification {
        val manager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            manager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    getString(R.string.app_name),
                    NotificationManager.IMPORTANCE_LOW
                )
            )
        }
        val open = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.notification_title))
            .setContentText(getString(R.string.notification_text))
            .setSmallIcon(android.R.drawable.ic_menu_share)
            .setContentIntent(open)
            .setOngoing(true)
            .build()
    }

    companion object {
        const val CHANNEL_ID = "atena_sync"
        const val NOTIFICATION_ID = 18765
        const val ACTION_STOP = "com.openappslabs.sync.STOP"
        private const val ACTION_RESTART = "com.openappslabs.sync.RESTART"
        /** Start retries after a failed bind; the attempt number multiplies it. */
        private const val RETRY_DELAY_MS = 3_000L
        private const val MAX_START_ATTEMPTS = 5

        @Volatile
        var activeServer: AndroidServer? = null
            private set

        fun start(context: Context) {
            val intent = Intent(context, SyncForegroundService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        /** Rebuilds the local server without stopping the foreground service. */
        fun restart(context: Context) {
            val intent = Intent(context, SyncForegroundService::class.java)
                .setAction(ACTION_RESTART)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            context.startService(
                Intent(context, SyncForegroundService::class.java).setAction(ACTION_STOP)
            )
        }
    }
}
