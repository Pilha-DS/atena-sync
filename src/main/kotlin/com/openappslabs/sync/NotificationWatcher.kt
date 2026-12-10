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

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.slf4j.LoggerFactory
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Captures desktop notifications and draws remote ones.
 *
 * Capture: tails `~/.local/share/atena-notify/history.jsonl` written by
 * `atena-notifyd` (the session notification server). Without that history file
 * the watcher stays quiet — Plasma alone does not expose a stable feed.
 * Off by default in this build: the mirror is phone → PC, so the desktop only
 * applies what arrives (`ATENA_SYNC_NOTIFICATIONS_CAPTURE=1` re-enables it).
 *
 * Apply: `notify-send` / `gdbus` with [NotificationService.BRIDGE_APP_NAME] so
 * the echo back into the history is ignored and does not loop.
 */
class NotificationWatcher(
    private val notifications: NotificationService,
    private val config: Config,
    private val scope: CoroutineScope,
    private val deviceName: String,
    private val onLocalItem: (NotificationItemDto) -> Unit = {}
) : NotificationApplier {
    private val log = LoggerFactory.getLogger(NotificationWatcher::class.java)
    private val json = Json { ignoreUnknownKeys = true }
    private val running = AtomicBoolean(false)
    private var job: Job? = null
    private var lastOffset = 0L
    private val echoKeys = java.util.Collections.synchronizedSet(mutableSetOf<String>())

    fun start() {
        if (!config.notificationsEnabled) {
            log.info("notification sync disabled by configuration")
            return
        }
        if (!config.notificationsCapture) {
            log.info("desktop notification capture off: mirroring is phone → PC only")
            return
        }
        if (!running.compareAndSet(false, true)) return
        val history = historyPath()
        if (Files.isRegularFile(history)) {
            lastOffset = Files.size(history)
        }
        job = scope.launch {
            log.info("notification sync via {}", history)
            while (isActive && running.get()) {
                runCatching { drain(history) }
                    .onFailure { log.debug("notification history drain failed: {}", it.message) }
                delay(POLL_MS)
            }
        }
    }

    fun stop() {
        running.set(false)
        job?.cancel()
        job = null
    }

    /**
     * Shows a notification on this desktop.
     *
     * Used by the relay commands (`notify`) as well as by the mirror, so the
     * bridge app name and the echo suppression stay in one place: a command
     * notification is not republished as an item of its own.
     */
    fun show(title: String, body: String, urgency: Int = 1): Boolean {
        echoKeys += fingerprint(NotificationService.BRIDGE_APP_NAME, title, body)
        val ok = notifySend(title, body, urgency)
        if (!ok) echoKeys -= fingerprint(NotificationService.BRIDGE_APP_NAME, title, body)
        return ok
    }

    override fun applyRemote(item: NotificationItemDto): Boolean {        if (notifications.isPaused()) return false
        val title = item.title.ifBlank { item.appName.ifBlank { "Notificação" } }
        val body = buildString {
            val from = item.originName.ifBlank { item.originDeviceId }.take(40)
            if (from.isNotBlank()) append('[').append(from).append("] ")
            val app = item.appName.ifBlank { item.appId }
            if (app.isNotBlank() && !title.contains(app, ignoreCase = true)) {
                append(app).append('\n')
            }
            append(item.body)
        }.trim()
        echoKeys += fingerprint(NotificationService.BRIDGE_APP_NAME, title, body)
        echoKeys += fingerprint(NotificationService.BRIDGE_APP_NAME, title, item.body)
        val ok = notifySend(title, body, item.urgency)
        if (!ok) {
            echoKeys -= fingerprint(NotificationService.BRIDGE_APP_NAME, title, body)
            echoKeys -= fingerprint(NotificationService.BRIDGE_APP_NAME, title, item.body)
        }
        return ok
    }

    private fun drain(history: Path) {
        if (!Files.isRegularFile(history)) return
        if (notifications.isPaused()) {
            lastOffset = Files.size(history)
            return
        }
        val size = Files.size(history)
        if (size < lastOffset) lastOffset = 0L
        if (size == lastOffset) return
        Files.newInputStream(history).use { input ->
            input.skip(lastOffset)
            val chunk = input.readBytes()
            lastOffset += chunk.size.toLong()
            val text = String(chunk, StandardCharsets.UTF_8)
            for (line in text.lineSequence()) {
                val trimmed = line.trim()
                if (trimmed.isEmpty()) continue
                ingestHistoryLine(trimmed)
            }
        }
    }

    private fun ingestHistoryLine(line: String) {
        val obj = runCatching { json.parseToJsonElement(line).jsonObject }.getOrNull() ?: return
        val app = obj["app"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
        val title = obj["title"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
        val body = obj["body"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
        if (title.isEmpty() && body.isEmpty()) return
        if (isBridgeApp(app)) return
        if (fingerprint(app, title, body) in echoKeys) return
        val urgent = obj["urgent"]?.jsonPrimitive?.booleanOrNull == true
        val id = obj["id"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val item = NotificationItemDto(
            sourceKey = if (id.isNotBlank()) "desktop:$id" else "desktop:${fingerprint(app, title, body)}",
            appId = app.ifBlank { "desktop" },
            appName = app.ifBlank { "Desktop" },
            title = title,
            body = body,
            urgency = if (urgent) 2 else 1,
            originDeviceId = "", // filled by publish()
            originName = deviceName
        )
        val response = notifications.publish(item)
        if (response.stored) onLocalItem(response.item)
    }

    private fun notifySend(title: String, body: String, urgency: Int): Boolean {
        val level = when (urgency) {
            0 -> "low"
            2 -> "critical"
            else -> "normal"
        }
        if (commandExists("notify-send")) {
            val code = runCatching {
                ProcessBuilder(
                    "notify-send",
                    "--app-name=${NotificationService.BRIDGE_APP_NAME}",
                    "--urgency=$level",
                    "--expire-time=8000",
                    title,
                    body
                ).redirectErrorStream(true).start().waitFor()
            }.getOrDefault(1)
            if (code == 0) return true
        }
        if (commandExists("gdbus")) {
            val code = runCatching {
                ProcessBuilder(
                    "gdbus", "call", "--session",
                    "--dest", "org.freedesktop.Notifications",
                    "--object-path", "/org/freedesktop/Notifications",
                    "--method", "org.freedesktop.Notifications.Notify",
                    NotificationService.BRIDGE_APP_NAME,
                    "0",
                    "",
                    title,
                    body,
                    "[]",
                    "{}",
                    "8000"
                ).redirectErrorStream(true).start().waitFor()
            }.getOrDefault(1)
            return code == 0
        }
        log.warn("could not show remote notification: notify-send/gdbus missing")
        return false
    }

    companion object {
        private const val POLL_MS = 800L

        fun historyPath(): Path {
            val xdg = System.getenv("XDG_DATA_HOME")?.trim()?.takeIf { it.isNotEmpty() }
            val base = if (xdg != null) Paths.get(xdg) else Paths.get(System.getProperty("user.home"), ".local", "share")
            return base.resolve("atena-notify").resolve("history.jsonl")
        }

        fun isBridgeApp(app: String): Boolean {
            val cleaned = app.trim()
            return cleaned.equals(NotificationService.BRIDGE_APP_NAME, ignoreCase = true) ||
                cleaned.startsWith("Atena Sync", ignoreCase = true)
        }

        fun fingerprint(app: String, title: String, body: String): String =
            "$app\u0000$title\u0000$body"

        private fun commandExists(name: String): Boolean =
            System.getenv("PATH").orEmpty().split(':').any { dir ->
                Files.isExecutable(Paths.get(dir, name))
            }
    }
}
