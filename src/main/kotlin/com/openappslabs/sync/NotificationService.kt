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

import org.slf4j.LoggerFactory
import java.util.UUID

/**
 * Notification history shared between this device and its peers.
 *
 * Append-only, ordered by `sync_seq`, same cursor model as the clipboard.
 * The daemon stores the full text payload (title + body) and does not interpret
 * actions: mirroring is display-only on purpose.
 */
class NotificationService(
    private val database: Database,
    private val events: EventBus? = null,
    private val history: Int = DEFAULT_HISTORY
) {
    private val log = LoggerFactory.getLogger(NotificationService::class.java)

    fun publish(item: NotificationItemDto, skipIfEmpty: Boolean = true): NotificationPublishResponse {
        val title = item.title.trim()
        val body = item.body.trim()
        if (skipIfEmpty && title.isEmpty() && body.isEmpty()) {
            return NotificationPublishResponse(stored = false, reason = "empty")
        }
        val now = System.currentTimeMillis()
        val stored = item.copy(
            itemId = item.itemId.ifBlank { UUID.randomUUID().toString() },
            sourceKey = item.sourceKey.trim(),
            appId = item.appId.trim(),
            appName = item.appName.trim().ifBlank { item.appId.trim() },
            title = title,
            body = body,
            urgency = item.urgency.coerceIn(0, 2),
            originDeviceId = item.originDeviceId.ifBlank { database.deviceId() },
            originName = item.originName.trim(),
            createdAt = if (item.createdAt > 0L) item.createdAt else now
        )

        val inserted = database.write { connection ->
            val duplicate = connection.query(
                "SELECT sync_seq FROM notification_items WHERE item_id = ?", stored.itemId
            ) { it.getLong(1) }
            if (duplicate != null) return@write false

            // Same popup again (our own apply echo, or a sticky update with no
            // new text) is not news: keep one row.
            val newest = connection.query(
                """
                SELECT app_id, title, body, origin_device_id FROM notification_items
                ORDER BY sync_seq DESC LIMIT 1
                """.trimIndent()
            ) { arrayOf(it.getString(1), it.getString(2), it.getString(3), it.getString(4)) }
            if (newest != null &&
                newest[0] == stored.appId &&
                newest[1] == stored.title &&
                newest[2] == stored.body &&
                newest[3] == stored.originDeviceId
            ) {
                return@write false
            }

            val seq = (connection.query("SELECT value FROM meta WHERE key = ?", Database.KEY_NOTIFICATION_SEQ) {
                it.getString(1)
            }?.toLongOrNull() ?: 0L) + 1L
            connection.execute(
                "INSERT INTO meta(key, value) VALUES(?, ?) " +
                    "ON CONFLICT(key) DO UPDATE SET value = excluded.value",
                Database.KEY_NOTIFICATION_SEQ, seq.toString()
            )
            connection.execute(
                """
                INSERT INTO notification_items(
                    sync_seq, item_id, source_key, app_id, app_name, title, body,
                    urgency, origin_device_id, origin_name, created_at, applied
                ) VALUES(?,?,?,?,?,?,?,?,?,?,?,?)
                """.trimIndent(),
                seq,
                stored.itemId,
                stored.sourceKey,
                stored.appId,
                stored.appName,
                stored.title,
                stored.body,
                stored.urgency,
                stored.originDeviceId,
                stored.originName,
                stored.createdAt,
                if (stored.applied) 1 else 0
            )
            prune(connection)
            true
        }

        if (!inserted) {
            return NotificationPublishResponse(item = stored, stored = false, reason = "duplicate")
        }
        events?.emit(EVENT_NOTIFICATION_ITEM, stored.itemId)
        log.debug(
            "notification item {} app={} origin={}",
            stored.itemId, stored.appId, stored.originDeviceId
        )
        return NotificationPublishResponse(item = stored, stored = true)
    }

    fun listSince(since: Long, limit: Int = 200): NotificationItemsResponse = database.read { connection ->
        val rows = connection.queryList(
            """
            SELECT sync_seq, item_id, source_key, app_id, app_name, title, body,
                   urgency, origin_device_id, origin_name, created_at, applied
            FROM notification_items WHERE sync_seq > ? ORDER BY sync_seq ASC LIMIT ?
            """.trimIndent(),
            since, limit
        ) { row ->
            row.getLong(1) to row.readItem()
        }
        NotificationItemsResponse(
            items = rows.map { it.second },
            nextSince = rows.lastOrNull()?.first ?: since,
            paused = paused(connection)
        )
    }

    fun isPaused(): Boolean = database.read { connection -> paused(connection) }

    fun setPaused(value: Boolean) {
        database.write { connection ->
            connection.execute(
                "INSERT INTO meta(key, value) VALUES(?, ?) " +
                    "ON CONFLICT(key) DO UPDATE SET value = excluded.value",
                Database.KEY_NOTIFICATION_PAUSED, if (value) "1" else "0"
            )
        }
        events?.emit(EVENT_NOTIFICATION_STATE, if (value) "paused" else "resumed")
    }

    fun markApplied(itemId: String) {
        database.write { connection ->
            connection.execute("UPDATE notification_items SET applied = 1 WHERE item_id = ?", itemId)
        }
    }

    /**
     * True when [itemId] is the most recent item that came from a peer, so a
     * batch pulled or relayed at once does not pop old notifications again.
     */
    fun isNewestRemote(itemId: String, ownDeviceId: String): Boolean = database.read { connection ->
        connection.query(
            "SELECT item_id FROM notification_items WHERE origin_device_id <> ? " +
                "ORDER BY sync_seq DESC LIMIT 1",
            ownDeviceId
        ) { it.getString(1) } == itemId
    }

    fun find(itemId: String): NotificationItemDto? = database.read { connection ->
        connection.query(
            """
            SELECT sync_seq, item_id, source_key, app_id, app_name, title, body,
                   urgency, origin_device_id, origin_name, created_at, applied
            FROM notification_items WHERE item_id = ?
            """.trimIndent(),
            itemId
        ) { it.readItem() }
    }

    /**
     * Limpa o histórico local sem resetar o contador de sequência. Resetar
     * aqui quebrava o sync de vez: o par guarda um cursor alto e todo item
     * novo (voltar a 1, 2, 3…) caía abaixo dele e nunca mais era puxado.
     * A sequência é monotônica de propósito — é ela que ordena o protocolo.
     */
    fun clear() {
        database.write { connection ->
            connection.execute("DELETE FROM notification_items")
        }
        events?.emit(EVENT_NOTIFICATION_STATE, "cleared")
    }

    fun stats(): NotificationStateResponse = database.read { connection ->
        val items = connection.query("SELECT COUNT(*) FROM notification_items") { it.getInt(1) } ?: 0
        NotificationStateResponse(
            enabled = true,
            paused = paused(connection),
            history = history,
            items = items
        )
    }

    private fun paused(connection: java.sql.Connection): Boolean =
        connection.query("SELECT value FROM meta WHERE key = ?", Database.KEY_NOTIFICATION_PAUSED) {
            it.getString(1)
        } in setOf("1", "true", "yes")

    /** Keeps the newest [history] popups; the older ones stop existing. */
    private fun prune(connection: java.sql.Connection) {
        connection.execute(
            "DELETE FROM notification_items WHERE sync_seq <= (" +
                "SELECT sync_seq FROM notification_items ORDER BY sync_seq DESC LIMIT 1 OFFSET ?)",
            history
        )
    }

    /**
     * Applies the limit right away. Without this a smaller history only takes
     * effect on the next publish, so a database that was already over the cap
     * would stay over it until something new arrived.
     */
    fun trimHistory() = database.write { connection -> prune(connection) }

    private fun java.sql.ResultSet.readItem() = NotificationItemDto(
        itemId = getString(2),
        sourceKey = getString(3),
        appId = getString(4),
        appName = getString(5),
        title = getString(6),
        body = getString(7),
        urgency = getInt(8),
        originDeviceId = getString(9),
        originName = getString(10),
        createdAt = getLong(11),
        applied = getInt(12) != 0
    )

    companion object {
        const val EVENT_NOTIFICATION_ITEM = "notification.item"
        const val EVENT_NOTIFICATION_STATE = "notification.state"

        /** Shown as the desktop/Android app name when applying a remote popup. */
        const val BRIDGE_APP_NAME = "Atena Sync"

        const val DEFAULT_HISTORY = 10
    }
}
