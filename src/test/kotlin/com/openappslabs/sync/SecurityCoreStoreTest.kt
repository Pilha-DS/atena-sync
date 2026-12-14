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

import com.openappslabs.atena.sdk.store.PushOutcome
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import java.nio.file.Files
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** Additive Security Core behavior in the Sync daemon: downgrade guard and opaque records. */
class SecurityCoreStoreTest {

    private fun b64(bytes: ByteArray) = Base64.getEncoder().encodeToString(bytes)

    private fun secureEnvelope() = Json.parseToJsonElement(
        """
        {"format":"atena-envelope-v2","version":2,"suite":"X25519-HKDF-SHA256-AES256GCM",
         "contextId":"ctx-1","keyId":"key-1","generation":1,
         "nonce":"${b64(ByteArray(12))}","header":{"deviceId":"device-a"},
         "ciphertext":"${b64("opaque-content".toByteArray())}",
         "signature":"${b64(ByteArray(64))}"}
        """.trimIndent()
    )

    @Test
    fun `secure stream rejects downgrade to legacy plaintext`() {
        val dir = Files.createTempDirectory("atena-sync-security-store")
        val database = Database(dir.resolve("sync.db"))
        database.init("pairing-token", "device-a")
        val store = AppStreamStore(database, 1024L * 1024L) { database.deviceId() }

        val legacy = AppStreamPushRequest(
            contract = "app.test/data@1",
            updatedAt = 1_000L,
            originDeviceId = "device-a",
            data = JsonPrimitive("legacy")
        )
        assertIs<PushOutcome.Applied>(store.push("app.test", "atena_1", legacy))

        val malformedSecure = legacy.copy(
            updatedAt = 1_500L,
            securityProfile = "SECURE",
            securityVersion = 2,
            data = JsonPrimitive("still-plaintext")
        )
        assertIs<PushOutcome.InvalidSecureEnvelope>(
            store.push("app.test", "atena_1", malformedSecure)
        )

        val secure = legacy.copy(
            updatedAt = 2_000L,
            securityProfile = "SECURE",
            securityVersion = 2,
            data = secureEnvelope()
        )
        val applied = store.push("app.test", "atena_1", secure)
        assertIs<PushOutcome.Applied>(applied)
        assertEquals("SECURE", applied.stream.securityProfile)
        assertEquals(2, applied.stream.securityVersion)

        val downgrade = legacy.copy(updatedAt = 3_000L)
        assertIs<PushOutcome.Conflict>(store.push("app.test", "atena_1", downgrade))

        // Remote replication applies the same monotonic rule.
        val dirB = Files.createTempDirectory("atena-sync-security-remote")
        val databaseB = Database(dirB.resolve("sync.db"))
        databaseB.init("pairing-token", "device-b")
        val storeB = AppStreamStore(databaseB, 1024L * 1024L) { databaseB.deviceId() }
        assertTrue(storeB.applyRemote(applied.stream))
        val remoteLegacy = applied.stream.copy(
            updatedAt = 4_000L,
            securityProfile = "LEGACY",
            securityVersion = 0,
            data = JsonPrimitive("remote-downgrade")
        )
        assertFalse(storeB.applyRemote(remoteLegacy))
    }

    @Test
    fun `sync security records are opaque idempotent and channel context is separate`() {
        val dir = Files.createTempDirectory("atena-sync-security-records")
        val database = Database(dir.resolve("sync.db"))
        database.init("pairing-token", "device-a")
        val security = SyncSecurity(database, dir)

        val record = SyncSecurityRecordDto(
            recordId = "rec-sync-1",
            kind = "revocation",
            payload = "opaque-signed-record",
            createdAt = 1234L
        )
        assertTrue(security.putRecord(record))
        assertTrue(security.putRecord(record))
        assertFalse(security.putRecord(record.copy(payload = "tampered")))
        assertEquals(1, security.records().size)
        assertEquals("opaque-signed-record", security.records("revocation").single().payload)
        assertEquals(1, security.status().records)
        assertTrue(security.status().ciphertextOnly)
        assertTrue(security.channelContextFor("device-b").startsWith("sync-channel:"))
        assertEquals(
            security.channelContextFor("device-b"),
            security.channelContextFor("device-b")
        )
        assertTrue(security.channelContextFor("device-b") != security.channelContextFor("device-c"))
    }
}
