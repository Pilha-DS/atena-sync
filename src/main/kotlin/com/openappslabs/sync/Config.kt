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

import java.net.InetAddress
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.UUID

/**
 * Daemon configuration from environment + XDG paths.
 *
 *  - `ATENA_SYNC_LOOPBACK_PORT`  default 18765 (127.0.0.1 only)
 *  - `ATENA_SYNC_LAN_PORT`       default 18766
 *  - `ATENA_SYNC_DATA_DIR`       default ~/.local/share/atena-sync
 *  - `ATENA_SYNC_TOKEN`          pairing token; otherwise generated and stored
 *  - `ATENA_SYNC_HUB_URL`        optional internet fallback (Atena Hub)
 *  - `ATENA_SYNC_HUB_TOKEN`      token for the hub
 *  - `ATENA_SYNC_DEVICE_NAME`    shown to peers
 *  - `ATENA_SYNC_DEVICE_ID`      stable id; otherwise generated
 *  - `ATENA_SYNC_DISABLE_MDNS`   set to 1 to skip discovery
 *  - `ATENA_SYNC_TRANSPORTS`     csv bootstrap, e.g. `lan,hub_wifi` (default: lan+hub_wifi)
 *  - `ATENA_MAX_SNAPSHOT_KB`     cap for one universal app snapshot (default 8192)
 *  - `ATENA_MAX_BLOB_MB`         cap for one universal app file (default 256)
 *  - `ATENA_SYNC_LEGACY_HUB`     `0` stops the old hub bridge for legacy streams (default 1)
 *  - `ATENA_SYNC_NOTIFICATIONS`  `0` disables notification mirroring (default 1)
 *  - `ATENA_SYNC_NOTIFICATIONS_CAPTURE` `1` publishes this desktop's popups too
 *                                       (default 0: only phone → PC in this build)
 *  - `ATENA_SYNC_COMMANDS`       `0` disables relay commands (default 1, but inert
 *                                until a public key exists — see below)
 *  - `ATENA_SYNC_COMMANDS_PUBKEY` Ed25519 public key that signs relay commands;
 *                                defaults to `~/.config/atena-sync/commands.pub`
 *  - `ATENA_SYNC_INBOX_POLL_MS`  how often the relay inbox is polled, in ms
 *                                (default 1000; the round trip is one poll)
 *  - `ATENA_SYNC_INBOX_WS`       `0` disables the live inbox socket, leaving only
 *                                the poll (default 1: the daemon keeps a
 *                                WebSocket open and is woken by the hub)
 */
data class Config(
    val loopbackPort: Int,
    val lanPort: Int,
    val dataDir: Path,
    val tokenOverride: String?,
    val hubUrl: String?,
    val hubToken: String?,
    val deviceName: String,
    val deviceIdOverride: String?,
    val disableMdns: Boolean,
    val transportsCsv: String? = null,
    val clipboardEnabled: Boolean = true,
    val clipboardMaxBytes: Long = ClipboardService.DEFAULT_MAX_BYTES,
    val clipboardHistory: Int = ClipboardService.DEFAULT_HISTORY,
    val clipboardAutoApply: Boolean = true,
    val notificationsEnabled: Boolean = true,
    val notificationsHistory: Int = NotificationService.DEFAULT_HISTORY,
    val notificationsAutoApply: Boolean = true,
    /**
     * Whether this desktop publishes its own popups to the peers. Off by
     * default: the mirror is phone → PC, so the PC only draws what arrives.
     */
    val notificationsCapture: Boolean = false,
    /** A stream is a state snapshot, not a backup: keep it bounded. */
    val maxSnapshotBytes: Long = 8L * 1024L * 1024L,
    val maxBlobBytes: Long = 256L * 1024L * 1024L,
    /**
     * Legacy hub bridge: the old notes/agenda streams are still copied to the
     * hub while old clients exist. The universal app streams have their own
     * hub lane and do not depend on this flag.
     */
    val legacyHub: Boolean = true,
    /**
     * Accept signed commands from the Jarvis server over the hub relay.
     *
     * On by default because the switch that matters is the public key: with no
     * `commandsPubKeyFile` on disk nothing verifies, so the feature is inert
     * until the operator copies `commands.pub` here. A frame that fails the
     * signature is dropped, never executed.
     */
    val commandsEnabled: Boolean = true,
    val commandsPubKeyFile: Path = defaultCommandsPubKeyFile(),
    /**
     * How often the relay inbox is polled, in milliseconds.
     *
     * This is the whole latency of a signed command: the server leaves the
     * frame in the queue and nothing wakes the daemon, so the answer arrives
     * on the next poll. 1 s is the "it feels immediate" setting for voice; it
     * costs one GET per second per device against the hub, which is why it is
     * configurable instead of hardcoded.
     */
    val inboxPollMs: Long = DEFAULT_INBOX_POLL_MS,
    /**
     * Keep a WebSocket open for the inbox instead of waiting for the next poll.
     *
     * The hub answers on the same socket, so a command that used to wait up to
     * [inboxPollMs] arrives in one round trip. The poll stays as the fallback:
     * when the socket drops the daemon is exactly where it was before, and it
     * reconnects with backoff.
     */
    val inboxWebSocket: Boolean = true
) {
    val databaseFile: Path get() = dataDir.resolve("atena-sync.db")

    companion object {
        fun fromEnv(env: Map<String, String> = System.getenv()): Config {
            fun value(vararg keys: String): String? = keys
                .firstNotNullOfOrNull { env[it]?.trim()?.takeIf(String::isNotEmpty) }

            val xdgData = value("XDG_DATA_HOME")?.let { Paths.get(it) }
                ?: Paths.get(System.getProperty("user.home"), ".local", "share")
            val defaultData = xdgData.resolve("atena-sync")

            return Config(
                loopbackPort = value("ATENA_SYNC_LOOPBACK_PORT")?.toIntOrNull() ?: DEFAULT_LOOPBACK_PORT,
                lanPort = value("ATENA_SYNC_LAN_PORT")?.toIntOrNull() ?: DEFAULT_LAN_PORT,
                dataDir = Paths.get(value("ATENA_SYNC_DATA_DIR") ?: defaultData.toString()),
                tokenOverride = value("ATENA_SYNC_TOKEN"),
                hubUrl = value("ATENA_SYNC_HUB_URL")?.let { normalizeHubUrl(it) },
                hubToken = value("ATENA_SYNC_HUB_TOKEN"),
                deviceName = value("ATENA_SYNC_DEVICE_NAME")
                    ?: runCatching { InetAddress.getLocalHost().hostName }.getOrNull()?.take(40)
                    ?: "atena-sync",
                deviceIdOverride = value("ATENA_SYNC_DEVICE_ID"),
                disableMdns = value("ATENA_SYNC_DISABLE_MDNS") in setOf("1", "true", "yes"),
                transportsCsv = value("ATENA_SYNC_TRANSPORTS"),
                clipboardEnabled = value("ATENA_SYNC_CLIPBOARD") !in setOf("0", "false", "no"),
                clipboardMaxBytes = value("ATENA_SYNC_CLIPBOARD_MAX_BYTES")?.toLongOrNull()?.takeIf { it > 0 }
                    ?: ClipboardService.DEFAULT_MAX_BYTES,
                clipboardHistory = value("ATENA_SYNC_CLIPBOARD_HISTORY")?.toIntOrNull()?.takeIf { it > 0 }
                    ?: ClipboardService.DEFAULT_HISTORY,
                clipboardAutoApply = value("ATENA_SYNC_CLIPBOARD_AUTOAPPLY") !in setOf("0", "false", "no"),
                notificationsEnabled = value("ATENA_SYNC_NOTIFICATIONS") !in setOf("0", "false", "no"),
                notificationsHistory = value("ATENA_SYNC_NOTIFICATIONS_HISTORY")?.toIntOrNull()?.takeIf { it > 0 }
                    ?: NotificationService.DEFAULT_HISTORY,
                notificationsAutoApply = value("ATENA_SYNC_NOTIFICATIONS_AUTOAPPLY") !in setOf("0", "false", "no"),
                notificationsCapture = value("ATENA_SYNC_NOTIFICATIONS_CAPTURE") in setOf("1", "true", "yes"),
                maxSnapshotBytes = (value("ATENA_MAX_SNAPSHOT_KB")?.toLongOrNull() ?: 8192L) * 1024L,
                maxBlobBytes = (value("ATENA_MAX_BLOB_MB")?.toLongOrNull() ?: 256L) * 1024L * 1024L,
                legacyHub = value("ATENA_SYNC_LEGACY_HUB") !in setOf("0", "false", "no"),
                commandsEnabled = value("ATENA_SYNC_COMMANDS") !in setOf("0", "false", "no"),
                commandsPubKeyFile = value("ATENA_SYNC_COMMANDS_PUBKEY")
                    ?.let { Paths.get(it) }
                    ?: defaultCommandsPubKeyFile(),
                // Floor of 250 ms: below that the poll is pure busy-wait and
                // the hub sees more requests than the link can carry.
                inboxPollMs = value("ATENA_SYNC_INBOX_POLL_MS")?.toLongOrNull()
                    ?.coerceAtLeast(MIN_INBOX_POLL_MS)
                    ?: DEFAULT_INBOX_POLL_MS,
                inboxWebSocket = value("ATENA_SYNC_INBOX_WS") !in setOf("0", "false", "no")
            )
        }

        /**
         * `$XDG_CONFIG_HOME/atena-sync/commands.pub`, next to the other user
         * configuration and deliberately outside the data dir: it is trust
         * material, not state.
         */        fun defaultCommandsPubKeyFile(): Path {
            val xdg = System.getenv("XDG_CONFIG_HOME")?.trim()?.takeIf { it.isNotEmpty() }
            val base = if (xdg != null) {
                Paths.get(xdg)
            } else {
                Paths.get(System.getProperty("user.home"), ".config")
            }
            return base.resolve("atena-sync").resolve("commands.pub")
        }
    }
}

internal fun newToken(): String = UUID.randomUUID().toString().replace("-", "")

/** Default inbox poll: the answer to a signed command lands within this window. */
const val DEFAULT_INBOX_POLL_MS = 1_000L

/** Anything faster is busy-wait: no frame ever waits less than a link round trip. */
const val MIN_INBOX_POLL_MS = 250L

internal fun normalizeHubUrl(raw: String): String {
    val trimmed = raw.trim().trimEnd('/')
    if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) return trimmed
    val host = trimmed.substringBefore('/')
    val isPrivate = host.startsWith("192.168.") ||
        host.startsWith("10.") ||
        host.matches(Regex("""127\..*""")) ||
        host.startsWith("172.") ||
        host.startsWith("[") ||
        host.all { it.isDigit() || it == '.' || it == ':' }
    val scheme = if (isPrivate) "http" else "https"
    return "$scheme://$trimmed"
}

internal fun ensureDir(path: Path) {
    Files.createDirectories(path)
}
