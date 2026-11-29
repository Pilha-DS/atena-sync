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

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import java.util.concurrent.atomic.AtomicInteger

/**
 * Draws a notification that arrived from a peer (usually the PC).
 *
 * Uses a dedicated channel so the user can mute mirrored popups without
 * silencing the daemon's own foreground service. The package name of this
 * app is skipped by [AtenaNotificationListener], which breaks the echo loop.
 */
class AndroidNotificationApplier(
    private val context: Context
) : NotificationApplier {
    private val seq = AtomicInteger(2_000)

    override fun applyRemote(item: NotificationItemDto): Boolean {
        ensureChannel()
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            ?: return false
        val from = item.originName.ifBlank { item.originDeviceId }.take(40)
        val app = item.appName.ifBlank { item.appId }
        val title = item.title.ifBlank { app.ifBlank { "Notificação" } }
        val body = buildString {
            if (from.isNotBlank()) append('[').append(from).append("] ")
            if (app.isNotBlank() && !title.contains(app, ignoreCase = true)) {
                append(app).append('\n')
            }
            append(item.body)
        }.trim().ifBlank { title }
        val id = seq.incrementAndGet()
        val builder = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_notify_chat)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setAutoCancel(true)
            .setPriority(
                when (item.urgency) {
                    0 -> NotificationCompat.PRIORITY_LOW
                    2 -> NotificationCompat.PRIORITY_HIGH
                    else -> NotificationCompat.PRIORITY_DEFAULT
                }
            )
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setGroup(GROUP_KEY)
        return runCatching {
            manager.notify(id, builder.build())
            true
        }.getOrElse {
            Log.w(TAG, "could not show remote notification: ${it.message}")
            false
        }
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                "Notificações espelhadas",
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                description = "Notificações vindas do PC ou de outro aparelho pareado"
            }
        )
    }

    companion object {
        private const val TAG = "AtenaNotifApply"
        const val CHANNEL_ID = "atena_mirrored_notifications"
        const val GROUP_KEY = "atena_mirrored"
    }
}
