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

import com.openappslabs.atena.sdk.model.RelayFrameDto
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.Signature
import java.util.Base64
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The signature is the security boundary, so these tests are about what is
 * refused as much as about what runs: unsigned, tampered, stale and replayed
 * frames must all be dropped without a reply.
 */
class RelayCommandsTest {

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    private class Harness(
        val database: Database,
        val keys: KeyPair,
        val sent: MutableList<Triple<String, String, String>>,
        val notified: MutableList<Triple<String, String, Int>>,
        val executor: RelayCommands
    )

    private fun harness(notifyResult: Boolean = true): Harness {
        val dir = createTempDirectory("atena-commands")
        val database = Database(dir.resolve("atena.db"))
        database.init(null, null)

        val keys = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
        val publicFile = dir.resolve("commands.pub")
        publicFile.toFile().writeText(pem(keys))

        val config = Config.fromEnv(
            mapOf(
                "ATENA_SYNC_DATA_DIR" to dir.toString(),
                "ATENA_SYNC_DEVICE_NAME" to "pc-de-teste",
                "ATENA_SYNC_COMMANDS_PUBKEY" to publicFile.toString()
            )
        )

        val sent = mutableListOf<Triple<String, String, String>>()
        val notified = mutableListOf<Triple<String, String, Int>>()
        val executor = RelayCommands(
            database = database,
            config = config,
            notify = { title, body, urgency ->
                notified += Triple(title, body, urgency)
                notifyResult
            },
            localIp = { "192.168.15.22" },
            push = { to, kind, payload ->
                sent += Triple(to, kind, payload)
                true
            }
        )
        return Harness(database, keys, sent, notified, executor)
    }

    private fun pem(keys: KeyPair): String {
        val der = Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(keys.public.encoded)
        return "-----BEGIN PUBLIC KEY-----\n$der\n-----END PUBLIC KEY-----\n"
    }

    private fun sign(keys: KeyPair, body: String): String {
        val signer = Signature.getInstance("Ed25519")
        signer.initSign(keys.private as PrivateKey)
        signer.update(body.toByteArray(Charsets.UTF_8))
        return Base64.getEncoder().encodeToString(signer.sign())
    }

    private fun frame(
        keys: KeyPair,
        id: String = "cmd-1",
        action: String = RelayCommands.ACTION_STATUS,
        args: String = "{}",
        ts: Long = System.currentTimeMillis(),
        replyTo: String = "jarvis"
    ): RelayFrameDto {
        val body = """{"op":"control","id":"$id","action":"$action","args":$args,"ts":$ts,"replyTo":"$replyTo"}"""
        return RelayFrameDto(
            fromDeviceId = "jarvis",
            toDeviceId = "pc-de-teste.relay",
            kind = RelayCommands.KIND_CONTROL,
            payload = "${sign(keys, body)}.$body"
        )
    }

    private fun reply(harness: Harness): RelayCommands.ControlResponse {
        val sent = assertNotNull(harness.sent.lastOrNull(), "nenhuma resposta foi enviada")
        assertEquals("jarvis", sent.first)
        assertEquals(RelayCommands.KIND_RESULT, sent.second)
        return json.decodeFromString(RelayCommands.ControlResponse.serializer(), sent.third)
    }

    @Test
    fun statusAnswersWithTheMachineFacts() = runBlocking {
        val h = harness()

        assertTrue(h.executor.handle(frame(h.keys)))

        val response = reply(h)
        assertTrue(response.ok)
        assertEquals("cmd-1", response.id)
        assertEquals("pc-de-teste", response.data["deviceName"]?.jsonPrimitive?.contentOrNull)
        assertEquals("192.168.15.22", response.data["lanIp"]?.jsonPrimitive?.contentOrNull)
        assertTrue(response.data.containsKey("uptimeSeconds"))
    }

    @Test
    fun aTamperedBodyIsRefusedEvenWithAValidSignature() = runBlocking {
        val h = harness()
        val valid = frame(h.keys)
        val tampered = valid.copy(
            payload = valid.payload.substringBefore('.') + "." +
                valid.payload.substringAfter('.').replace("\"status\"", "\"notify\"")
        )

        assertTrue(h.executor.handle(tampered))
        assertTrue(h.sent.isEmpty(), "um corpo alterado não pode ser executado")
    }

    @Test
    fun anUnsignedFrameIsRefused() = runBlocking {
        val h = harness()
        val body = """{"op":"control","id":"x","action":"status","args":{},"ts":${System.currentTimeMillis()},"replyTo":"jarvis"}"""

        assertTrue(h.executor.handle(RelayFrameDto(kind = RelayCommands.KIND_CONTROL, payload = body)))
        assertTrue(h.sent.isEmpty())
    }

    @Test
    fun aStaleCommandIsRefused() = runBlocking {
        val h = harness()
        val old = System.currentTimeMillis() - RelayCommands.CLOCK_SKEW_MS - 5_000

        assertTrue(h.executor.handle(frame(h.keys, ts = old)))
        assertTrue(h.sent.isEmpty(), "um comando velho não pode ser reexecutado")
    }

    @Test
    fun theSameIdRunsOnlyOnce() = runBlocking {
        val h = harness()

        assertTrue(h.executor.handle(frame(h.keys)))
        assertTrue(h.executor.handle(frame(h.keys)))
        assertEquals(1, h.sent.size, "o mesmo id não pode executar duas vezes")
    }

    @Test
    fun anUnknownActionIsRefusedWithAReason() = runBlocking {
        val h = harness()

        assertTrue(h.executor.handle(frame(h.keys, action = "shell.run")))

        val response = reply(h)
        assertFalse(response.ok)
        assertTrue(response.error.contains("não permitida"))
    }

    @Test
    fun notifyReachesTheDesktop() = runBlocking {
        val h = harness()

        assertTrue(
            h.executor.handle(
                frame(h.keys, action = RelayCommands.ACTION_NOTIFY, args = """{"title":"Oi","body":"do servidor"}""")
            )
        )

        assertEquals(Triple("Oi", "do servidor", 1), h.notified.single())
        assertTrue(reply(h).ok)
    }

    @Test
    fun aNotificationThatTheDesktopRefusesIsReported() = runBlocking {
        val h = harness(notifyResult = false)

        assertTrue(
            h.executor.handle(frame(h.keys, action = RelayCommands.ACTION_NOTIFY, args = """{"title":"Oi"}"""))
        )

        val response = reply(h)
        assertFalse(response.ok)
        assertTrue(response.error.contains("notificação"))
    }

    @Test
    fun withoutThePublicKeyNothingRuns() = runBlocking {
        val dir = createTempDirectory("atena-commands-nokey")
        val config = Config.fromEnv(
            mapOf(
                "ATENA_SYNC_DATA_DIR" to dir.toString(),
                "ATENA_SYNC_COMMANDS_PUBKEY" to dir.resolve("missing.pub").toString()
            )
        )
        val database = Database(dir.resolve("atena.db")).also { it.init(null, null) }
        val keys = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
        val sent = mutableListOf<Triple<String, String, String>>()
        val executor = RelayCommands(
            database = database,
            config = config,
            notify = { _, _, _ -> true },
            localIp = { "" },
            push = { to, kind, payload ->
                sent += Triple(to, kind, payload)
                true
            }
        )

        assertTrue(executor.handle(frame(keys)))
        assertTrue(sent.isEmpty(), "sem chave confiável nenhum comando pode rodar")
    }

    @Test
    fun otherKindsAreLeftForTheOtherHandlers() = runBlocking {
        val h = harness()
        val frame = frame(h.keys)

        assertFalse(h.executor.handle(frame.copy(kind = "clipitem")))
        assertTrue(h.sent.isEmpty())
    }

    @Test
    fun theReplyGoesToTheReplyToInbox() = runBlocking {
        val h = harness()

        assertTrue(h.executor.handle(frame(h.keys, replyTo = "jarvis-casa")))

        assertEquals("jarvis-casa", h.sent.single().first)
    }

    @Test
    fun thePollIntervalDefaultsToOneSecond() {
        val config = Config.fromEnv(mapOf("ATENA_SYNC_DATA_DIR" to "/tmp/atena-poll-default"))

        assertEquals(DEFAULT_INBOX_POLL_MS, config.inboxPollMs)
        assertEquals(1_000L, config.inboxPollMs)
    }

    @Test
    fun thePollIntervalIsConfigurableWithAFloor() {
        fun poll(value: String) = Config.fromEnv(
            mapOf("ATENA_SYNC_DATA_DIR" to "/tmp/atena-poll", "ATENA_SYNC_INBOX_POLL_MS" to value)
        ).inboxPollMs

        assertEquals(2_500L, poll("2500"))
        // Below the floor is busy-wait, and an invalid number falls back.
        assertEquals(MIN_INBOX_POLL_MS, poll("10"))
        assertEquals(DEFAULT_INBOX_POLL_MS, poll("rápido"))
    }
}