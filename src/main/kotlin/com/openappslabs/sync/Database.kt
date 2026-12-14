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
import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Transport flags + relay replicas (jotter, agenda, agenda-timers).
 * Domain data still lives in each app's DB; this file only holds non-canonical copies.
 */
class Database(private val file: Path) {

    private val log = LoggerFactory.getLogger(Database::class.java)
    private val writeLock = ReentrantLock()

    @Volatile
    private var token: String = ""

    @Volatile
    private var deviceId: String = ""

    fun init(tokenOverride: String?, deviceIdOverride: String?) {
        ensureDir(file.toAbsolutePath().parent)
        open().use { connection ->
            connection.createStatement().use { it.execute("PRAGMA journal_mode=WAL") }
            createSchema(connection)
            migratePeerCursors(connection)
            token = if (tokenOverride != null) {
                setMeta(connection, KEY_TOKEN, tokenOverride)
                log.info("using pairing token from the environment")
                tokenOverride
            } else {
                val existing = meta(connection, KEY_TOKEN)
                if (existing != null) {
                    existing
                } else {
                    val generated = newToken()
                    setMeta(connection, KEY_TOKEN, generated)
                    log.info("generated a new pairing token")
                    generated
                }
            }
            deviceId = if (!deviceIdOverride.isNullOrBlank()) {
                setMeta(connection, KEY_DEVICE_ID, deviceIdOverride)
                deviceIdOverride
            } else {
                val existing = meta(connection, KEY_DEVICE_ID)
                if (existing != null) {
                    existing
                } else {
                    val generated = newToken()
                    setMeta(connection, KEY_DEVICE_ID, generated)
                    generated
                }
            }
            if (meta(connection, KEY_SEQ) == null) setMeta(connection, KEY_SEQ, "0")
            if (meta(connection, KEY_AGENDA_SEQ) == null) setMeta(connection, KEY_AGENDA_SEQ, "0")
            if (meta(connection, KEY_AGENDA_TIMERS_SEQ) == null) setMeta(connection, KEY_AGENDA_TIMERS_SEQ, "0")
            if (meta(connection, KEY_CLIPBOARD_SEQ) == null) setMeta(connection, KEY_CLIPBOARD_SEQ, "0")
            if (meta(connection, KEY_NOTIFICATION_SEQ) == null) setMeta(connection, KEY_NOTIFICATION_SEQ, "0")
        }
        log.info("database ready at {}", file.toAbsolutePath())
    }

    fun authToken(): String = token

    fun deviceId(): String = deviceId

    /** Hot-swap pairing token (e.g. after accepting a nearby peer). */
    fun setAuthToken(newToken: String) {
        val cleaned = newToken.trim()
        require(cleaned.length >= 8) { "token too short" }
        write { connection -> setMeta(connection, KEY_TOKEN, cleaned) }
        token = cleaned
    }

    fun pairedDeviceIds(): Set<String> =
        read { meta(it, KEY_PAIRED_DEVICES) }
            ?.split(',')
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() }
            ?.toSet()
            .orEmpty()

    fun addPairedDevice(deviceId: String) {
        val id = deviceId.trim()
        if (id.isEmpty()) return
        write { connection ->
            val current = meta(connection, KEY_PAIRED_DEVICES)
                ?.split(',')
                ?.map { it.trim() }
                ?.filter { it.isNotEmpty() }
                ?.toMutableSet()
                ?: mutableSetOf()
            current.add(id)
            setMeta(connection, KEY_PAIRED_DEVICES, current.sorted().joinToString(","))
        }
    }

    fun upsertLanEndpoint(deviceId: String, host: String, port: Int, deviceName: String = "") {
        val id = deviceId.trim()
        val h = host.trim()
        if (id.isEmpty() || h.isEmpty() || port <= 0) return
        write { connection ->
            connection.execute(
                "INSERT INTO lan_endpoints(device_id, host, port, device_name, updated_at) VALUES(?,?,?,?,?) " +
                    "ON CONFLICT(device_id) DO UPDATE SET host = excluded.host, port = excluded.port, " +
                    "device_name = excluded.device_name, updated_at = excluded.updated_at",
                id, h, port, deviceName.trim(), System.currentTimeMillis()
            )
        }
    }

    fun listLanEndpoints(): List<LanEndpoint> = read { connection ->
        connection.queryList(
            "SELECT device_id, host, port, device_name, updated_at FROM lan_endpoints ORDER BY updated_at DESC"
        ) {
            LanEndpoint(
                deviceId = it.getString(1),
                host = it.getString(2),
                port = it.getInt(3),
                deviceName = it.getString(4).orEmpty(),
                updatedAt = it.getLong(5)
            )
        }
    } ?: emptyList()

    fun tokenMatches(provided: String?): Boolean {
        val expected = token
        if (provided == null || expected.isEmpty() || provided.length != expected.length) return false
        var diff = 0
        for (i in provided.indices) diff = diff or (provided[i].code xor expected[i].code)
        return diff == 0
    }

    fun hubUrl(): String? = read { meta(it, KEY_HUB_URL) }?.takeIf { it.isNotBlank() }

    fun hubToken(): String? = read { meta(it, KEY_HUB_TOKEN) }?.takeIf { it.isNotBlank() }

    fun setHub(url: String?, token: String?) = write { connection ->
        if (url.isNullOrBlank() || token.isNullOrBlank()) {
            connection.execute("DELETE FROM meta WHERE key = ?", KEY_HUB_URL)
            connection.execute("DELETE FROM meta WHERE key = ?", KEY_HUB_TOKEN)
        } else {
            setMeta(connection, KEY_HUB_URL, normalizeHubUrl(url))
            setMeta(connection, KEY_HUB_TOKEN, token.trim())
        }
    }

    fun transportFlags(): String? = read { meta(it, KEY_TRANSPORTS) }

    fun setTransportFlags(csv: String) = write { connection ->
        setMeta(connection, KEY_TRANSPORTS, csv)
    }

    fun apAutoConnect(): Boolean = read { meta(it, KEY_AP_AUTO_CONNECT) } == "1"

    fun setApAutoConnect(enabled: Boolean) = write { connection ->
        setMeta(connection, KEY_AP_AUTO_CONNECT, if (enabled) "1" else "0")
    }

    fun apRoleMode(): String = ApAuto.normalizeRole(read { meta(it, KEY_AP_ROLE_MODE) })

    fun setApRoleMode(role: String) = write { connection ->
        setMeta(connection, KEY_AP_ROLE_MODE, ApAuto.normalizeRole(role))
    }

    /** JSON of the runtime scoring table. */
    fun transportWeights(): String? = read { meta(it, KEY_TRANSPORT_WEIGHTS) }

    fun setTransportWeights(raw: String) = write { connection ->
        setMeta(connection, KEY_TRANSPORT_WEIGHTS, raw)
    }

    /** JSON of the selector state (hysteresis, dwell, failures) across restarts. */
    fun transportSelection(): String? = read { meta(it, KEY_TRANSPORT_SELECTION) }

    fun setTransportSelection(raw: String) = write { connection ->
        setMeta(connection, KEY_TRANSPORT_SELECTION, raw)
    }

    /** Per-destination replication state, durable across restarts. */
    fun replicationTracker(): String? = read { meta(it, KEY_REPLICATION_TRACKER) }

    fun setReplicationTracker(raw: String) = write { connection ->
        setMeta(connection, KEY_REPLICATION_TRACKER, raw)
    }

    // --- heavy outbox ------------------------------------------------------

    fun enqueueTransfer(row: PendingTransferRow) = write { connection ->
        connection.execute(
            "INSERT INTO pending_transfers(op_id, target, app_id, atena_id, contract, payload, " +
                "updated_at, origin_device_id, size_bytes, kind, reason, attempts, created_at) " +
                "VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?) ON CONFLICT(op_id) DO NOTHING",
            row.opId, row.target, row.appId, row.atenaId, row.contract, row.payload,
            row.updatedAt, row.originDeviceId, row.sizeBytes, row.kind, row.reason,
            row.attempts, row.createdAt
        )
    }

    fun pendingTransfers(limit: Int = 50): List<PendingTransferRow> = read { connection ->
        val rows = mutableListOf<PendingTransferRow>()
        connection.query(
            "SELECT op_id, target, app_id, atena_id, contract, payload, updated_at, " +
                "origin_device_id, size_bytes, kind, reason, attempts, created_at " +
                "FROM pending_transfers ORDER BY created_at LIMIT ?",
            limit
        ) { rs ->
            rows.add(
                PendingTransferRow(
                    opId = rs.getString(1),
                    target = rs.getString(2),
                    appId = rs.getString(3),
                    atenaId = rs.getString(4),
                    contract = rs.getString(5),
                    payload = rs.getString(6),
                    updatedAt = rs.getLong(7),
                    originDeviceId = rs.getString(8),
                    sizeBytes = rs.getLong(9),
                    kind = rs.getString(10),
                    reason = rs.getString(11),
                    attempts = rs.getInt(12),
                    createdAt = rs.getLong(13)
                )
            )
        }
        rows
    } ?: emptyList()

    fun dropTransfer(opId: String) = write { connection ->
        connection.execute("DELETE FROM pending_transfers WHERE op_id = ?", opId)
    }

    fun bumpTransfer(opId: String) = write { connection ->
        connection.execute("UPDATE pending_transfers SET attempts = attempts + 1 WHERE op_id = ?", opId)
    }

    fun pendingTransferCount(): Int = read { connection ->
        connection.query("SELECT COUNT(*) FROM pending_transfers") { it.getInt(1) }
    } ?: 0

    fun hubPullCursor(stream: String): Long = read {
        meta(it, hubPullKey(stream))?.toLongOrNull() ?: 0L
    } ?: 0L

    fun setHubPullCursor(stream: String, cursor: Long) = write { connection ->
        setMeta(connection, hubPullKey(stream), cursor.toString())
    }

    fun hubPushCursor(stream: String): Long = read {
        meta(it, hubPushKey(stream))?.toLongOrNull() ?: 0L
    } ?: 0L

    fun setHubPushCursor(stream: String, cursor: Long) = write { connection ->
        setMeta(connection, hubPushKey(stream), cursor.toString())
    }

    /** Legacy jotter helpers used by older call sites. */
    fun hubCursor(): Long = hubPullCursor(SyncStreams.JOTTER)

    fun setHubCursor(cursor: Long) = setHubPullCursor(SyncStreams.JOTTER, cursor)

    fun hubPushCursor(): Long = hubPushCursor(SyncStreams.JOTTER)

    fun setHubPushCursor(cursor: Long) = setHubPushCursor(SyncStreams.JOTTER, cursor)

    fun peerPullCursor(peerDeviceId: String, stream: String = SyncStreams.JOTTER): Long = read {
        it.query(
            "SELECT pull_cursor FROM stream_cursors WHERE peer_id = ? AND stream = ?",
            peerDeviceId, stream
        ) { rs -> rs.getLong(1) } ?: 0L
    } ?: 0L

    fun peerPushCursor(peerDeviceId: String, stream: String = SyncStreams.JOTTER): Long = read {
        it.query(
            "SELECT push_cursor FROM stream_cursors WHERE peer_id = ? AND stream = ?",
            peerDeviceId, stream
        ) { rs -> rs.getLong(1) } ?: 0L
    } ?: 0L

    /**
     * Persists only the pull cursor, leaving the push cursor untouched. Used
     * by streams that are pull-only (clipboard), where a push cursor has no
     * meaning and must not be reset by an unrelated pull.
     */
    fun setPeerPullCursor(
        peerDeviceId: String,
        pullCursor: Long,
        stream: String = SyncStreams.JOTTER
    ) = write { connection ->
        connection.execute(
            "INSERT INTO stream_cursors(peer_id, stream, pull_cursor, push_cursor, updated_at) " +
                "VALUES(?,?,?,0,?) ON CONFLICT(peer_id, stream) DO UPDATE SET " +
                "pull_cursor = excluded.pull_cursor, updated_at = excluded.updated_at",
            peerDeviceId, stream, pullCursor, System.currentTimeMillis()
        )
    }

    fun setPeerCursors(
        peerDeviceId: String,
        pullCursor: Long,
        pushCursor: Long,
        stream: String = SyncStreams.JOTTER
    ) = write { connection ->
        connection.execute(
            "INSERT INTO stream_cursors(peer_id, stream, pull_cursor, push_cursor, updated_at) " +
                "VALUES(?,?,?,?,?) ON CONFLICT(peer_id, stream) DO UPDATE SET " +
                "pull_cursor = excluded.pull_cursor, push_cursor = excluded.push_cursor, " +
                "updated_at = excluded.updated_at",
            peerDeviceId, stream, pullCursor, pushCursor, System.currentTimeMillis()
        )
    }

    fun replicaCounts(): ReplicaCounts = read { connection ->
        ReplicaCounts(
            notes = connection.query("SELECT COUNT(*) FROM notes") { it.getInt(1) } ?: 0,
            events = connection.query("SELECT COUNT(*) FROM agenda_events") { it.getInt(1) } ?: 0,
            timers = connection.query("SELECT COUNT(*) FROM agenda_timers") { it.getInt(1) } ?: 0
        )
    }

    fun <T> read(block: (Connection) -> T): T = open().use(block)

    fun <T> write(block: (Connection) -> T): T = writeLock.withLock {
        open().use { connection ->
            connection.autoCommit = false
            try {
                val result = block(connection)
                connection.commit()
                result
            } catch (error: Throwable) {
                runCatching { connection.rollback() }
                throw error
            }
        }
    }

    private fun open(): Connection {
        val connection = DriverManager.getConnection("jdbc:sqlite:${file.toAbsolutePath()}")
        connection.createStatement().use { statement ->
            statement.execute("PRAGMA busy_timeout = 5000")
            statement.execute("PRAGMA synchronous = FULL")
        }
        return connection
    }

    private fun createSchema(connection: Connection) {
        val statements = listOf(
            """
            CREATE TABLE IF NOT EXISTS meta (
                key TEXT PRIMARY KEY,
                value TEXT NOT NULL
            )
            """.trimIndent(),
            """
            CREATE TABLE IF NOT EXISTS notes (
                uuid TEXT PRIMARY KEY,
                title TEXT NOT NULL DEFAULT '',
                content TEXT NOT NULL DEFAULT '',
                category TEXT NOT NULL DEFAULT '',
                created_time INTEGER NOT NULL,
                updated_time INTEGER NOT NULL,
                is_pinned INTEGER NOT NULL DEFAULT 0,
                is_locked INTEGER NOT NULL DEFAULT 0,
                is_trashed INTEGER NOT NULL DEFAULT 0,
                open_in_edit_mode INTEGER DEFAULT NULL,
                is_encrypted INTEGER NOT NULL DEFAULT 0,
                encryption_salt TEXT DEFAULT NULL,
                encrypted_content TEXT DEFAULT NULL,
                format TEXT NOT NULL DEFAULT 'text',
                sync_seq INTEGER NOT NULL
            )
            """.trimIndent(),
            "CREATE INDEX IF NOT EXISTS index_notes_sync_seq ON notes (sync_seq)",
            """
            CREATE TABLE IF NOT EXISTS tombstones (
                uuid TEXT PRIMARY KEY,
                deleted_at INTEGER NOT NULL,
                sync_seq INTEGER NOT NULL
            )
            """.trimIndent(),
            "CREATE INDEX IF NOT EXISTS index_tombstones_sync_seq ON tombstones (sync_seq)",
            """
            CREATE TABLE IF NOT EXISTS categories (
                name TEXT PRIMARY KEY,
                created_time INTEGER NOT NULL,
                sync_seq INTEGER NOT NULL
            )
            """.trimIndent(),
            "CREATE INDEX IF NOT EXISTS index_categories_sync_seq ON categories (sync_seq)",
            """
            CREATE TABLE IF NOT EXISTS peer_cursors (
                peer_id TEXT PRIMARY KEY,
                pull_cursor INTEGER NOT NULL,
                push_cursor INTEGER NOT NULL DEFAULT 0,
                updated_at INTEGER NOT NULL
            )
            """.trimIndent(),
            """
            CREATE TABLE IF NOT EXISTS stream_cursors (
                peer_id TEXT NOT NULL,
                stream TEXT NOT NULL,
                pull_cursor INTEGER NOT NULL,
                push_cursor INTEGER NOT NULL DEFAULT 0,
                updated_at INTEGER NOT NULL,
                PRIMARY KEY (peer_id, stream)
            )
            """.trimIndent(),
            """
            CREATE TABLE IF NOT EXISTS agenda_events (
                uuid TEXT PRIMARY KEY,
                title TEXT NOT NULL DEFAULT '',
                description TEXT NOT NULL DEFAULT '',
                location TEXT NOT NULL DEFAULT '',
                start_time INTEGER NOT NULL,
                end_time INTEGER NOT NULL,
                is_all_day INTEGER NOT NULL DEFAULT 0,
                color TEXT NOT NULL DEFAULT '',
                created_time INTEGER NOT NULL,
                updated_time INTEGER NOT NULL,
                sync_seq INTEGER NOT NULL
            )
            """.trimIndent(),
            "CREATE INDEX IF NOT EXISTS index_agenda_events_sync_seq ON agenda_events (sync_seq)",
            """
            CREATE TABLE IF NOT EXISTS agenda_tombstones (
                uuid TEXT PRIMARY KEY,
                deleted_at INTEGER NOT NULL,
                sync_seq INTEGER NOT NULL
            )
            """.trimIndent(),
            "CREATE INDEX IF NOT EXISTS index_agenda_tombstones_sync_seq ON agenda_tombstones (sync_seq)",
            """
            CREATE TABLE IF NOT EXISTS agenda_timers (
                uuid TEXT PRIMARY KEY,
                title TEXT NOT NULL DEFAULT '',
                end_time INTEGER NOT NULL,
                created_time INTEGER NOT NULL,
                updated_time INTEGER NOT NULL,
                sync_seq INTEGER NOT NULL
            )
            """.trimIndent(),
            "CREATE INDEX IF NOT EXISTS index_agenda_timers_sync_seq ON agenda_timers (sync_seq)",
            """
            CREATE TABLE IF NOT EXISTS agenda_timer_tombstones (
                uuid TEXT PRIMARY KEY,
                deleted_at INTEGER NOT NULL,
                sync_seq INTEGER NOT NULL
            )
            """.trimIndent(),
            "CREATE INDEX IF NOT EXISTS index_agenda_timer_tombstones_sync_seq ON agenda_timer_tombstones (sync_seq)",
            """
            CREATE TABLE IF NOT EXISTS instances (
                instance_id TEXT PRIMARY KEY,
                name TEXT NOT NULL,
                enabled INTEGER NOT NULL DEFAULT 1,
                created_at INTEGER NOT NULL,
                updated_at INTEGER NOT NULL
            )
            """.trimIndent(),
            """
            CREATE TABLE IF NOT EXISTS instance_markers (
                instance_id TEXT NOT NULL,
                marker TEXT NOT NULL,
                PRIMARY KEY (instance_id, marker)
            )
            """.trimIndent(),
            "CREATE INDEX IF NOT EXISTS index_instance_markers_marker ON instance_markers (marker)",
            """
            CREATE TABLE IF NOT EXISTS message_grants (
                id TEXT PRIMARY KEY,
                local_instance_id TEXT NOT NULL,
                remote_device_id TEXT NOT NULL,
                remote_instance_id TEXT NOT NULL DEFAULT '',
                marker TEXT NOT NULL DEFAULT '',
                created_at INTEGER NOT NULL
            )
            """.trimIndent(),
            """
            CREATE TABLE IF NOT EXISTS message_inbox (
                id TEXT PRIMARY KEY,
                from_instance_id TEXT NOT NULL,
                from_device_id TEXT NOT NULL,
                to_instance_id TEXT NOT NULL,
                to_device_id TEXT NOT NULL,
                marker TEXT NOT NULL DEFAULT '',
                content_type TEXT NOT NULL,
                payload_b64 TEXT NOT NULL,
                created_at INTEGER NOT NULL,
                delivered INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent(),
            "CREATE INDEX IF NOT EXISTS index_message_inbox_to ON message_inbox (to_instance_id, created_at)",
            """
            CREATE TABLE IF NOT EXISTS lan_endpoints (
                device_id TEXT PRIMARY KEY,
                host TEXT NOT NULL,
                port INTEGER NOT NULL,
                device_name TEXT NOT NULL DEFAULT '',
                updated_at INTEGER NOT NULL
            )
            """.trimIndent(),
            """
            CREATE TABLE IF NOT EXISTS clipboard_items (
                sync_seq INTEGER NOT NULL,
                item_id TEXT PRIMARY KEY,
                kind TEXT NOT NULL,
                text TEXT NOT NULL DEFAULT '',
                blob_id TEXT NOT NULL DEFAULT '',
                file_name TEXT NOT NULL DEFAULT '',
                mime_type TEXT NOT NULL DEFAULT 'text/plain',
                size_bytes INTEGER NOT NULL DEFAULT 0,
                origin_device_id TEXT NOT NULL DEFAULT '',
                origin_name TEXT NOT NULL DEFAULT '',
                created_at INTEGER NOT NULL,
                applied INTEGER NOT NULL DEFAULT 0,
                skipped INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent(),
            "CREATE INDEX IF NOT EXISTS index_clipboard_items_seq ON clipboard_items (sync_seq)",
            "CREATE INDEX IF NOT EXISTS index_clipboard_items_created ON clipboard_items (created_at)",
            """
            CREATE TABLE IF NOT EXISTS clipboard_blobs (
                item_id TEXT NOT NULL,
                position INTEGER NOT NULL,
                blob_id TEXT NOT NULL DEFAULT '',
                file_name TEXT NOT NULL DEFAULT '',
                mime_type TEXT NOT NULL DEFAULT 'text/plain',
                size_bytes INTEGER NOT NULL DEFAULT 0,
                PRIMARY KEY (item_id, position)
            )
            """.trimIndent(),
            "CREATE INDEX IF NOT EXISTS index_clipboard_blobs_id ON clipboard_blobs (blob_id)",
            """
            CREATE TABLE IF NOT EXISTS notification_items (
                sync_seq INTEGER NOT NULL,
                item_id TEXT PRIMARY KEY,
                source_key TEXT NOT NULL DEFAULT '',
                app_id TEXT NOT NULL DEFAULT '',
                app_name TEXT NOT NULL DEFAULT '',
                title TEXT NOT NULL DEFAULT '',
                body TEXT NOT NULL DEFAULT '',
                urgency INTEGER NOT NULL DEFAULT 1,
                origin_device_id TEXT NOT NULL DEFAULT '',
                origin_name TEXT NOT NULL DEFAULT '',
                created_at INTEGER NOT NULL,
                applied INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent(),
            "CREATE INDEX IF NOT EXISTS index_notification_items_seq ON notification_items (sync_seq)",
            "CREATE INDEX IF NOT EXISTS index_notification_items_created ON notification_items (created_at)",
            /**
             * Atena Protocol v1: one opaque snapshot per `(app_id, atena_id)`.
             * The daemon is single-user — the pairing token isolates the
             * device — so there is no user column here.
             */
            """
            CREATE TABLE IF NOT EXISTS app_streams (
                app_id TEXT NOT NULL,
                atena_id TEXT NOT NULL,
                contract TEXT NOT NULL DEFAULT '',
                revision INTEGER NOT NULL DEFAULT 0,
                content_type TEXT NOT NULL DEFAULT 'application/json',
                data TEXT,
                digest TEXT NOT NULL DEFAULT '',
                size INTEGER NOT NULL DEFAULT 0,
                updated_at INTEGER NOT NULL DEFAULT 0,
                server_time INTEGER NOT NULL DEFAULT 0,
                origin_device_id TEXT NOT NULL DEFAULT '',
                deleted INTEGER NOT NULL DEFAULT 0,
                deleted_at INTEGER NOT NULL DEFAULT 0,
                security_profile TEXT NOT NULL DEFAULT 'LEGACY',
                security_version INTEGER NOT NULL DEFAULT 0,
                PRIMARY KEY (app_id, atena_id)
            )
            """.trimIndent(),
            "CREATE INDEX IF NOT EXISTS index_app_streams_updated ON app_streams (updated_at)",
            """
            CREATE TABLE IF NOT EXISTS app_blobs (
                app_id TEXT NOT NULL,
                atena_id TEXT NOT NULL,
                name TEXT NOT NULL,
                hash TEXT NOT NULL,
                size INTEGER NOT NULL,
                content_type TEXT NOT NULL DEFAULT 'application/octet-stream',
                created_time INTEGER NOT NULL,
                updated_time INTEGER NOT NULL,
                deleted INTEGER NOT NULL DEFAULT 0,
                deleted_at INTEGER NOT NULL DEFAULT 0,
                PRIMARY KEY (app_id, atena_id, name)
            )
            """.trimIndent(),
            "CREATE INDEX IF NOT EXISTS index_app_blobs_hash ON app_blobs (hash)",
            "CREATE INDEX IF NOT EXISTS index_app_blobs_stream ON app_blobs (app_id, atena_id)",
            """
            CREATE TABLE IF NOT EXISTS pending_transfers (
                op_id TEXT PRIMARY KEY,
                target TEXT NOT NULL,
                app_id TEXT NOT NULL,
                atena_id TEXT NOT NULL,
                contract TEXT NOT NULL DEFAULT '',
                payload TEXT NOT NULL,
                updated_at INTEGER NOT NULL DEFAULT 0,
                origin_device_id TEXT NOT NULL DEFAULT '',
                size_bytes INTEGER NOT NULL DEFAULT 0,
                kind TEXT NOT NULL DEFAULT 'snapshot',
                reason TEXT NOT NULL DEFAULT '',
                attempts INTEGER NOT NULL DEFAULT 0,
                created_at INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent(),
            "CREATE INDEX IF NOT EXISTS index_pending_transfers_created ON pending_transfers (created_at)",
            // Security Core additive tables. The daemon only transports opaque
            // signed records and ciphertext envelopes; it never receives content keys.
            """
            CREATE TABLE IF NOT EXISTS security_authority (
                authority_id TEXT PRIMARY KEY,
                authority_json TEXT NOT NULL,
                updated_at INTEGER NOT NULL
            )
            """.trimIndent(),
            """
            CREATE TABLE IF NOT EXISTS security_records (
                record_id TEXT PRIMARY KEY,
                kind TEXT NOT NULL DEFAULT '',
                payload TEXT NOT NULL DEFAULT '',
                created_at INTEGER NOT NULL
            )
            """.trimIndent(),
            "CREATE INDEX IF NOT EXISTS index_security_records_kind ON security_records (kind)",
            """
            CREATE TABLE IF NOT EXISTS recovery_vaults (
                user_id INTEGER PRIMARY KEY,
                vault_json TEXT NOT NULL,
                vault_id TEXT NOT NULL DEFAULT '',
                version INTEGER NOT NULL DEFAULT 0,
                authority_epoch INTEGER NOT NULL DEFAULT 0,
                policy_version INTEGER NOT NULL DEFAULT 0,
                payload_sha256 TEXT NOT NULL DEFAULT '',
                updated_at INTEGER NOT NULL
            )
            """.trimIndent(),
            """
            CREATE TABLE IF NOT EXISTS recovery_requests (
                request_id TEXT PRIMARY KEY,
                user_id INTEGER NOT NULL,
                created_at INTEGER NOT NULL,
                expires_at INTEGER NOT NULL,
                consumed_at INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent(),
            """
            CREATE TABLE IF NOT EXISTS recovery_audit (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                user_id INTEGER NOT NULL,
                action TEXT NOT NULL,
                detail TEXT NOT NULL DEFAULT '',
                at INTEGER NOT NULL
            )
            """.trimIndent(),
            "CREATE INDEX IF NOT EXISTS index_recovery_audit_user ON recovery_audit (user_id, at)",
            """
            CREATE TABLE IF NOT EXISTS account_totp (
                user_id INTEGER PRIMARY KEY,
                secret TEXT NOT NULL DEFAULT '',
                confirmed INTEGER NOT NULL DEFAULT 0,
                updated_at INTEGER NOT NULL
            )
            """.trimIndent(),
            """
            CREATE TABLE IF NOT EXISTS account_backup_codes (
                user_id INTEGER NOT NULL,
                code_hash TEXT NOT NULL,
                consumed_at INTEGER NOT NULL DEFAULT 0,
                PRIMARY KEY (user_id, code_hash)
            )
            """.trimIndent()
        )
        connection.createStatement().use { statement ->
            statements.forEach { statement.execute(it) }
        }
        ensureColumn(connection, "app_streams", "security_profile", "TEXT NOT NULL DEFAULT 'LEGACY'")
        ensureColumn(connection, "app_streams", "security_version", "INTEGER NOT NULL DEFAULT 0")
    }

    /** Adds [column] to [table] when an older database does not have it yet. */
    private fun ensureColumn(connection: Connection, table: String, column: String, ddl: String) {
        val exists = connection.queryList("PRAGMA table_info($table)") { it.getString("name") }
            .contains(column)
        if (!exists) {
            connection.createStatement().use { it.execute("ALTER TABLE $table ADD COLUMN $column $ddl") }
            log.info("added column {}.{} (schema upgrade)", table, column)
        }
    }

    private fun migratePeerCursors(connection: Connection) {
        val legacy = connection.queryList(
            "SELECT peer_id, pull_cursor, push_cursor, updated_at FROM peer_cursors"
        ) {
            arrayOf(it.getString(1), it.getLong(2), it.getLong(3), it.getLong(4))
        }
        for (row in legacy) {
            connection.execute(
                "INSERT INTO stream_cursors(peer_id, stream, pull_cursor, push_cursor, updated_at) " +
                    "VALUES(?,?,?,?,?) ON CONFLICT(peer_id, stream) DO NOTHING",
                row[0], SyncStreams.JOTTER, row[1], row[2], row[3]
            )
        }
        // Migrate legacy hub cursors (jotter-only keys) if stream keys missing.
        val oldPull = meta(connection, KEY_HUB_CURSOR)
        val oldPush = meta(connection, KEY_HUB_PUSH_CURSOR)
        if (oldPull != null && meta(connection, hubPullKey(SyncStreams.JOTTER)) == null) {
            setMeta(connection, hubPullKey(SyncStreams.JOTTER), oldPull)
        }
        if (oldPush != null && meta(connection, hubPushKey(SyncStreams.JOTTER)) == null) {
            setMeta(connection, hubPushKey(SyncStreams.JOTTER), oldPush)
        }
    }

    private fun meta(connection: Connection, key: String): String? =
        connection.query("SELECT value FROM meta WHERE key = ?", key) { it.getString(1) }

    private fun setMeta(connection: Connection, key: String, value: String): String {
        connection.execute(
            "INSERT INTO meta(key, value) VALUES(?, ?) ON CONFLICT(key) DO UPDATE SET value = excluded.value",
            key, value
        )
        return value
    }

    companion object {
        const val KEY_TOKEN = "auth_token"
        const val KEY_PAIRED_DEVICES = "paired_devices"
        const val KEY_SEQ = "sync_seq"
        const val KEY_AGENDA_SEQ = "agenda_sync_seq"
        const val KEY_AGENDA_TIMERS_SEQ = "agenda_timers_sync_seq"
        const val KEY_DEVICE_ID = "device_id"
        const val KEY_HUB_URL = "hub_url"
        const val KEY_HUB_TOKEN = "hub_token"
        const val KEY_HUB_CURSOR = "hub_cursor"
        const val KEY_HUB_PUSH_CURSOR = "hub_push_cursor"
        const val KEY_TRANSPORTS = "transports"
        const val KEY_AP_AUTO_CONNECT = "ap_auto_connect"
        const val KEY_AP_ROLE_MODE = "ap_role_mode"
        const val KEY_TRANSPORT_WEIGHTS = "transport_weights"
        const val KEY_TRANSPORT_SELECTION = "transport_selection"
        const val KEY_REPLICATION_TRACKER = "replication_tracker"
        const val KEY_CLIPBOARD_SEQ = "clipboard_seq"
        const val KEY_CLIPBOARD_PAUSED = "clipboard_paused"
        const val KEY_NOTIFICATION_SEQ = "notification_seq"
        const val KEY_NOTIFICATION_PAUSED = "notification_paused"

        fun hubPullKey(stream: String) = "hub_pull:$stream"
        fun hubPushKey(stream: String) = "hub_push:$stream"
    }
}
