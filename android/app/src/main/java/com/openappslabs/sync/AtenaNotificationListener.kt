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
import android.os.Build
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log

/**
 * Captures every system notification on this phone and publishes it to the
 * local daemon, which then mirrors it to paired peers (PC, etc.).
 *
 * The user must enable this service in Android's notification access settings.
 * Own-package notifications (including ones we mirrored from the PC) are
 * ignored so the loop stops here.
 */
class AtenaNotificationListener : NotificationListenerService() {

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null) return
        if (sbn.packageName == packageName) return
        if (sbn.isOngoing) return
        val server = SyncApp.serverOrNull() ?: return
        val service = server.notifications() ?: return
        if (service.isPaused()) return
        val item = extract(sbn) ?: return
        val response = service.publish(item)
        if (response.stored) {
            server.notificationSync()?.publishToPeers(response.item)
            Log.d(TAG, "posted ${response.item.appId}: ${response.item.title}")
        }
    }

    private fun extract(sbn: StatusBarNotification): NotificationItemDto? {
        val n = sbn.notification ?: return null
        val extras = n.extras ?: return null
        val title = extras.charSeq(Notification.EXTRA_TITLE)
        val text = extras.charSeq(Notification.EXTRA_TEXT)
        val bigText = extras.charSeq(Notification.EXTRA_BIG_TEXT)
        val subText = extras.charSeq(Notification.EXTRA_SUB_TEXT)
        val infoText = extras.charSeq(Notification.EXTRA_INFO_TEXT)
        val summary = extras.charSeq(Notification.EXTRA_SUMMARY_TEXT)
        val lines = extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)
            ?.mapNotNull { it?.toString()?.trim()?.takeIf(String::isNotEmpty) }
            .orEmpty()

        val body = buildString {
            val main = when {
                bigText.isNotBlank() -> bigText
                text.isNotBlank() -> text
                else -> ""
            }
            if (main.isNotBlank()) append(main)
            for (line in lines) {
                if (line == main || line == title) continue
                if (isNotEmpty()) append('\n')
                append(line)
            }
            if (subText.isNotBlank() && !contains(subText)) {
                if (isNotEmpty()) append('\n')
                append(subText)
            }
            if (infoText.isNotBlank() && !contains(infoText)) {
                if (isNotEmpty()) append('\n')
                append(infoText)
            }
            if (summary.isNotBlank() && !contains(summary)) {
                if (isNotEmpty()) append('\n')
                append(summary)
            }
        }.trim()

        if (title.isBlank() && body.isBlank()) return null

        val appName = runCatching {
            val pm = packageManager
            val appInfo = if (Build.VERSION.SDK_INT >= 33) {
                pm.getApplicationInfo(sbn.packageName, android.content.pm.PackageManager.ApplicationInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                pm.getApplicationInfo(sbn.packageName, 0)
            }
            pm.getApplicationLabel(appInfo).toString()
        }.getOrDefault(sbn.packageName)

        val urgency = when {
            n.priority >= Notification.PRIORITY_HIGH -> 2
            n.priority <= Notification.PRIORITY_LOW -> 0
            else -> 1
        }

        return NotificationItemDto(
            sourceKey = "android:${sbn.packageName}:${sbn.id}:${sbn.tag.orEmpty()}",
            appId = sbn.packageName,
            appName = appName,
            title = title,
            body = body,
            urgency = urgency,
            originDeviceId = "",
            originName = serverDeviceName(),
            createdAt = sbn.postTime.takeIf { it > 0L } ?: System.currentTimeMillis()
        )
    }

    private fun serverDeviceName(): String =
        SyncApp.serverOrNull()?.statusSnapshot()?.deviceName
            ?: android.os.Build.MODEL

    private fun android.os.Bundle.charSeq(key: String): String =
        getCharSequence(key)?.toString()?.trim().orEmpty()

    companion object {
        private const val TAG = "AtenaNotifListen"
    }
}
