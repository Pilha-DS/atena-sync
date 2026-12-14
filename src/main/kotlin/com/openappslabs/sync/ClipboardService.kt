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
 * Clipboard history shared between this device and its peers.
 *
 * Items are append-only and ordered by `sync_seq`, so a peer only asks for
 * what it has not seen. The daemon does not interpret payloads: text travels
 * inline, images and files travel as a [blobId] (sha256) served by [BlobStore].
 *
 * Pausing is a global flag on purpose: it is the only honest way to stop a
 * password manager's copy from leaving the machine.
 */
class ClipboardService(
    private val database: Database,
    private val blobs: BlobStore? = null,
    private val events: EventBus? = null,
    private val maxBytes: Long = DEFAULT_MAX_BYTES,
    private val history: Int = DEFAULT_HISTORY
) {
    private val log = LoggerFactory.getLogger(ClipboardService::class.java)

    /** Stores one item and returns it with the assigned sequence. */
    fun publish(item: ClipboardItemDto, skipIfEmpty: Boolean = true): ClipboardPublishResponse {
        val text = item.text
        val itemBlobs = item.fileBlobs()
        val blobId = itemBlobs.firstOrNull()?.blobId?.trim() ?: item.blobId.trim()
        if (skipIfEmpty && text.isEmpty() && blobId.isEmpty()) {
            return ClipboardPublishResponse(stored = false, reason = "empty")
        }
        val kind = normalizeKind(item.kind, text, blobId)
        val size = when {
            item.sizeBytes > 0L -> item.sizeBytes
            itemBlobs.isNotEmpty() -> itemBlobs.sumOf { it.sizeBytes }
            text.isNotEmpty() -> text.toByteArray(Charsets.UTF_8).size.toLong()
            else -> 0L
        }
        // A blob above the limit never gets transferred; the metadata still
        // reaches the other side so the user sees what was skipped.
        val skipped = item.skipped || size > maxBytes
        val now = System.currentTimeMillis()
        val stored = item.copy(
            itemId = item.itemId.ifBlank { UUID.randomUUID().toString() },
            kind = kind,
            blobId = if (skipped) "" else blobId,
            blobs = if (skipped) emptyList() else itemBlobs,
            originDeviceId = item.originDeviceId.ifBlank { database.deviceId() },
            createdAt = if (item.createdAt > 0L) item.createdAt else now,
            sizeBytes = size,
            skipped = skipped
        )

        val inserted = database.write { connection ->
            val duplicate = connection.query(
                "SELECT sync_seq FROM clipboard_items WHERE item_id = ?", stored.itemId
            ) { it.getLong(1) }
            if (duplicate != null) return@write false

            // Same payload copied again (our own apply echo, or the operator
            // pressing copy twice) is not news: keep one row.
            val newest = connection.query(
                "SELECT kind, text, blob_id FROM clipboard_items ORDER BY sync_seq DESC LIMIT 1"
            ) { Triple(it.getString(1), it.getString(2), it.getString(3)) }
            if (newest != null &&
                newest.first == stored.kind &&
                newest.second == stored.text &&
                newest.third == stored.blobId
            ) {
                return@write false
            }

            val seq = (connection.query("SELECT value FROM meta WHERE key = ?", Database.KEY_CLIPBOARD_SEQ) {
                it.getString(1)
            }?.toLongOrNull() ?: 0L) + 1L
            connection.execute(
                "INSERT INTO meta(key, value) VALUES(?, ?) " +
                    "ON CONFLICT(key) DO UPDATE SET value = excluded.value",
                Database.KEY_CLIPBOARD_SEQ, seq.toString()
            )
            connection.execute(
                """
                INSERT INTO clipboard_items(
                    sync_seq, item_id, kind, text, blob_id, file_name, mime_type,
                    size_bytes, origin_device_id, origin_name, created_at, applied, skipped
                ) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)
                """.trimIndent(),
                seq,
                stored.itemId,
                stored.kind,
                stored.text,
                stored.blobId,
                stored.fileName,
                stored.mimeType,
                stored.sizeBytes,
                stored.originDeviceId,
                stored.originName,
                stored.createdAt,
                if (stored.applied) 1 else 0,
                if (stored.skipped) 1 else 0
            )
            if (!stored.skipped) {
                stored.blobs.forEachIndexed { index, blob ->
                    connection.execute(
                        """
                        INSERT INTO clipboard_blobs(
                            item_id, position, blob_id, file_name, mime_type, size_bytes
                        ) VALUES(?,?,?,?,?,?)
                        """.trimIndent(),
                        stored.itemId, index, blob.blobId, blob.fileName, blob.mimeType,
                        blob.sizeBytes
                    )
                }
            }
            prune(connection)
            true
        }

        if (!inserted) {
            return ClipboardPublishResponse(item = stored, stored = false, reason = "duplicate")
        }
        events?.emit(EVENT_CLIPBOARD_ITEM, stored.itemId)
        log.debug("clipboard item {} ({}) origin={}", stored.itemId, stored.kind, stored.originDeviceId)
        // Histórico curto: o payload que saiu da janela vira órfão. Fora da
        // transação de propósito, para o GC não rodar segurando o lock.
        blobs?.collect(referencedBlobIds())
        return ClipboardPublishResponse(item = stored, stored = true)
    }

    /** Items after [since], oldest first. */
    fun listSince(since: Long, limit: Int = 200): ClipboardItemsResponse = database.read { connection ->
        val rows = connection.queryList(
            """
            SELECT sync_seq, item_id, kind, text, blob_id, file_name, mime_type,
                   size_bytes, origin_device_id, origin_name, created_at, applied, skipped
            FROM clipboard_items WHERE sync_seq > ? ORDER BY sync_seq ASC LIMIT ?
            """.trimIndent(),
            since, limit
        ) { row ->
            row.getLong(1) to connection.readItem(row)
        }
        ClipboardItemsResponse(
            items = rows.map { it.second },
            nextSince = rows.lastOrNull()?.first ?: since,
            paused = paused(connection)
        )
    }

    fun findItem(itemId: String): ClipboardItemDto? = database.read { connection ->
        connection.query(
            """
            SELECT sync_seq, item_id, kind, text, blob_id, file_name, mime_type,
                   size_bytes, origin_device_id, origin_name, created_at, applied, skipped
            FROM clipboard_items WHERE item_id = ?
            """.trimIndent(),
            itemId
        ) { connection.readItem(it) }
    }

    fun isPaused(): Boolean = database.read { connection -> paused(connection) }

    fun setPaused(value: Boolean) {
        database.write { connection ->
            connection.execute(
                "INSERT INTO meta(key, value) VALUES(?, ?) " +
                    "ON CONFLICT(key) DO UPDATE SET value = excluded.value",
                Database.KEY_CLIPBOARD_PAUSED, if (value) "1" else "0"
            )
        }
        events?.emit(EVENT_CLIPBOARD_STATE, if (value) "paused" else "resumed")
    }

    /** Marks an item as written to the local clipboard, so it is not reapplied. */
    fun markApplied(itemId: String) {
        database.write { connection ->
            connection.execute("UPDATE clipboard_items SET applied = 1 WHERE item_id = ?", itemId)
        }
    }

    fun markAppliedFromPeer(originDeviceId: String) {
        database.write { connection ->
            connection.execute(
                "UPDATE clipboard_items SET applied = 1 WHERE origin_device_id = ?",
                originDeviceId
            )
        }
    }

    /** The newest item that did not come from this device. */
    fun newestRemote(excludingDeviceId: String): ClipboardItemDto? = database.read { connection ->
        connection.query(
            """
            SELECT sync_seq, item_id, kind, text, blob_id, file_name, mime_type,
                   size_bytes, origin_device_id, origin_name, created_at, applied, skipped
            FROM clipboard_items
            WHERE origin_device_id <> ? AND skipped = 0
            ORDER BY sync_seq DESC LIMIT 1
            """.trimIndent(),
            excludingDeviceId
        ) { connection.readItem(it) }
    }

    /**
     * True when [itemId] is the most recent item that came from a peer.
     *
     * A catch-up delivers a batch, and applying every item of it would replay
     * the history onto the local clipboard — the desktop watcher then sees each
     * write and the phone's keyboard re-publishes each one as a brand new item.
     * Only the newest item of the batch lands on the clipboard; the others stay
     * in the history.
     */
    fun isNewestRemote(itemId: String, ownDeviceId: String): Boolean = database.read { connection ->
        connection.query(
            "SELECT item_id FROM clipboard_items WHERE origin_device_id <> ? " +
                "ORDER BY sync_seq DESC LIMIT 1",
            ownDeviceId
        ) { it.getString(1) } == itemId
    }

    fun find(itemId: String): ClipboardItemDto? = database.read { connection ->
        connection.query(
            """
            SELECT sync_seq, item_id, kind, text, blob_id, file_name, mime_type,
                   size_bytes, origin_device_id, origin_name, created_at, applied, skipped
            FROM clipboard_items WHERE item_id = ?
            """.trimIndent(),
            itemId
        ) { connection.readItem(it) }
    }

    /** Blob ids still referenced by stored items; the GC keeps these. */
    fun referencedBlobIds(): Set<String> = database.read { connection ->
        connection.queryList(
            "SELECT DISTINCT blob_id FROM clipboard_items WHERE blob_id <> ''"
        ) { it.getString(1) }.toSet() +
            connection.queryList(
                "SELECT DISTINCT blob_id FROM clipboard_blobs WHERE blob_id <> ''"
            ) { it.getString(1) }
    }

    /**
     * Limpa o histórico local sem resetar o contador de sequência. Resetar
     * aqui quebrava o sync de vez: o par guarda um cursor alto e todo item
     * novo (voltar a 1, 2, 3…) caía abaixo dele e nunca mais era puxado.
     * A sequência é monotônica de propósito — é ela que ordena o protocolo.
     */
    fun clear() {
        database.write { connection ->
            connection.execute("DELETE FROM clipboard_blobs")
            connection.execute("DELETE FROM clipboard_items")
        }
        events?.emit(EVENT_CLIPBOARD_STATE, "cleared")
    }

    fun stats(): ClipboardStateResponse = database.read { connection ->
        val items = connection.query("SELECT COUNT(*) FROM clipboard_items") { it.getInt(1) } ?: 0
        val bytes = connection.query("SELECT COALESCE(SUM(size_bytes), 0) FROM clipboard_items") {
            it.getLong(1)
        } ?: 0L
        ClipboardStateResponse(
            enabled = true,
            paused = paused(connection),
            maxBytes = maxBytes,
            history = history,
            items = items,
            bytes = bytes
        )
    }

    private fun paused(connection: java.sql.Connection): Boolean =
        connection.query("SELECT value FROM meta WHERE key = ?", Database.KEY_CLIPBOARD_PAUSED) {
            it.getString(1)
        } in setOf("1", "true", "yes")

    /** Keeps the newest [history] rows; blobs are collected by [BlobStore]. */
    private fun prune(connection: java.sql.Connection) {
        connection.execute(
            "DELETE FROM clipboard_items WHERE sync_seq <= (" +
                "SELECT sync_seq FROM clipboard_items ORDER BY sync_seq DESC LIMIT 1 OFFSET ?)",
            history
        )
        connection.execute(
            "DELETE FROM clipboard_blobs " +
                "WHERE item_id NOT IN (SELECT item_id FROM clipboard_items)"
        )
    }

    /**
     * Applies the limit right away. Without this a smaller history only takes
     * effect on the next publish, so a database that was already over the cap
     * would stay over it until something new arrived.
     */
    fun trimHistory() = database.write { connection -> prune(connection) }

    private fun java.sql.Connection.readItem(row: java.sql.ResultSet) = ClipboardItemDto(
        itemId = row.getString(2),
        kind = row.getString(3),
        text = row.getString(4),
        blobId = row.getString(5),
        fileName = row.getString(6),
        mimeType = row.getString(7),
        sizeBytes = row.getLong(8),
        originDeviceId = row.getString(9),
        originName = row.getString(10),
        createdAt = row.getLong(11),
        applied = row.getInt(12) != 0,
        skipped = row.getInt(13) != 0,
        syncSeq = row.getLong(1),
        blobs = queryList(
            """
            SELECT blob_id, file_name, mime_type, size_bytes
            FROM clipboard_blobs WHERE item_id = ? ORDER BY position
            """.trimIndent(),
            row.getString(2)
        ) { ClipboardBlobDto(it.getString(1), it.getString(2), it.getString(3), it.getLong(4)) }
    )

    companion object {
        const val EVENT_CLIPBOARD_ITEM = "clipboard.item"
        const val EVENT_CLIPBOARD_STATE = "clipboard.state"

        const val KIND_TEXT = "text"
        const val KIND_IMAGE = "image"
        const val KIND_FILES = "files"

        const val DEFAULT_MAX_BYTES = 25L * 1024 * 1024

        /** Histórico curto: o que passa disso é descartado pelo mais antigo. */
        const val DEFAULT_HISTORY = 10

        /**
         * Kind wins over payload when already valid; otherwise infer from the
         * MIME/payload so a client that omits it still stores sanely.
         */
        fun normalizeKind(kind: String, text: String, blobId: String): String {
            val cleaned = kind.trim().lowercase()
            if (cleaned in setOf(KIND_TEXT, KIND_IMAGE, KIND_FILES)) return cleaned
            if (blobId.isNotEmpty()) return KIND_IMAGE
            return if (text.isNotEmpty()) KIND_TEXT else KIND_TEXT
        }
    }
}
