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

import com.openappslabs.atena.sdk.discovery.DiscoveredPeer
import com.openappslabs.atena.sdk.model.RelayFrameDto
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.serialization.json.Json
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TransferConsistencyTest {

    private val chunk = RelayClipboard.CHUNK_BYTES

    // --- In-memory hub relay + devices ------------------------------------

    private sealed interface Action {
        data object Pass : Action
        data object Drop : Action
        data class Replace(val payload: String) : Action
    }

    private data class Frame(
        val from: String,
        val to: String,
        val kind: String,
        val payload: String
    )

    private class TestNetwork {
        val relays = java.util.concurrent.ConcurrentHashMap<String, RelayClipboard>()
        val frames = CopyOnWriteArrayList<Frame>()
        @Volatile
        var transform: ((String, String, String, String) -> Action)? = null

        fun register(id: String, relay: RelayClipboard) {
            relays[id] = relay
        }

        fun remove(id: String) {
            relays.remove(id)
        }

        fun sendNow(from: String, to: String, kind: String, payload: String): Boolean {
            val target = relays[to] ?: return false
            val frame = RelayFrameDto(
                fromDeviceId = from,
                toDeviceId = to,
                kind = kind,
                payload = payload
            )
            return target.handle(frame)
        }

        fun deliver(from: String, to: String, kind: String, payload: String): Boolean {
            frames += Frame(from, to, kind, payload)
            val action = transform?.invoke(from, to, kind, payload) ?: Action.Pass
            return when (action) {
                // The hub accepting a frame is transport acceptance only; it
                // returns true even when the recipient rejects the content.
                Action.Pass -> {
                    sendNow(from, to, kind, payload)
                    true
                }
                // Frames accepted by the hub but never reaching the recipient
                // (or a lost ack) still return true to the sender's push.
                Action.Drop -> true
                is Action.Replace -> {
                    sendNow(from, to, kind, action.payload)
                    true
                }
            }
        }
    }

    private class Device(
        val id: String,
        val root: Path,
        val network: TestNetwork,
        clock: () -> Long = { System.currentTimeMillis() }
    ) {
        val dir: Path = root.resolve(id)
        val db = Database(dir.resolve("atena-sync.db")).also { it.init("token-$id", id) }
        val blobs = BlobStore(dir)
        /** Test seam to inject durable-write failures at runtime. */
        @Volatile
        var failStateWrites: Boolean = false
        val state = TransferStateStore(
            dir.resolve("transfer-state.json"),
            clock = clock,
            failWrites = { failStateWrites }
        )
        val scope = CoroutineScope(Dispatchers.Unconfined)
        val peers = PeerRegistry()
        val clipboard = ClipboardService(db, blobs, history = 1000, maxBytes = 64L * 1024 * 1024)
        val notifications = NotificationService(db, history = 1000)
        val config = Config(
            loopbackPort = 0,
            lanPort = 0,
            dataDir = dir,
            tokenOverride = "token-$id",
            hubUrl = null,
            hubToken = null,
            deviceName = id,
            deviceIdOverride = id,
            disableMdns = true,
            clipboardEnabled = true,
            clipboardHistory = 1000,
            clipboardAutoApply = false,
            notificationsEnabled = false,
            notificationsAutoApply = false
        )
        val relay = RelayClipboard(
            database = db,
            peers = peers,
            clipboard = clipboard,
            notifications = notifications,
            blobs = blobs,
            clipboardApplier = null,
            notificationApplier = null,
            config = config,
            scope = scope,
            hub = { null },
            metered = { false },
            state = state,
            frameSender = { target, from, kind, payload ->
                network.deliver(from, target.removeSuffix(".relay"), kind, payload)
            }
        )

        init {
            blobs.addReferenceProvider { state.protectedBlobIds() }
            network.register(id, relay)
        }
    }

    private fun newDevice(
        id: String,
        root: Path,
        network: TestNetwork,
        register: Boolean = true,
        clock: () -> Long = { System.currentTimeMillis() }
    ): Device =
        Device(id, root, network, clock).also { if (!register) network.remove(id) }

    private fun link(a: Device, b: Device) {
        a.db.addPairedDevice(b.id)
        b.db.addPairedDevice(a.id)
    }

    private fun payload(size: Int = 8 * chunk, seed: Int = 7): ByteArray =
        ByteArray(size) { ((it * 31 + seed) and 0xff).toByte() }

    private fun fileItem(device: Device, bytes: ByteArray, itemId: String = "item-1"): ClipboardItemDto {
        val sha = device.blobs.put(bytes, device.blobs.sha256(bytes)).getOrThrow()
        return ClipboardItemDto(
            itemId = itemId,
            kind = "files",
            blobId = sha,
            fileName = "file.bin",
            mimeType = "application/octet-stream",
            sizeBytes = bytes.size.toLong(),
            originDeviceId = device.id,
            originName = device.id,
            createdAt = 1000L,
            blobs = listOf(ClipboardBlobDto(sha, "file.bin", "application/octet-stream", bytes.size.toLong()))
        )
    }

    private fun publishFrom(device: Device, item: ClipboardItemDto) {
        device.clipboard.publish(item)
        device.relay.publish(item)
    }

    private fun blobFrames(network: TestNetwork, from: String? = null): List<Frame> =
        network.frames.filter { it.kind == RelayClipboard.KIND_BLOB && (from == null || it.from == from) }

    private fun assertReceiverValidated(receiver: Device, sha: String, bytes: ByteArray) {
        assertTrue(receiver.blobs.exists(sha), "receiver must have the blob")
        assertTrue(receiver.blobs.verify(sha), "receiver blob must match its sha256")
        assertEquals(receiver.blobs.sha256(bytes), sha)
        assertEquals(bytes.size.toLong(), receiver.blobs.size(sha))
        assertEquals(TransferDeliveryState.VERIFIED, receiver.state.incoming(sha)?.state)
    }

    private fun assertSenderVerified(sender: Device, target: String, itemId: String, sha: String) {
        assertEquals(TransferDeliveryState.VERIFIED, sender.state.outgoing(target, sha)?.state)
        assertEquals(TransferDeliveryState.VERIFIED, sender.state.outgoingItem(target, itemId)?.state)
    }

    private fun dropAllAfterBlobs(network: TestNetwork, senderId: String, deliverCount: Int) {
        var delivered = 0
        network.transform = { from, _, kind, _ ->
            if (from == senderId && kind == RelayClipboard.KIND_BLOB) {
                if (delivered < deliverCount) {
                    delivered++
                    Action.Pass
                } else {
                    Action.Drop
                }
            } else if (delivered >= deliverCount && from == senderId) {
                Action.Drop
            } else {
                Action.Pass
            }
        }
    }

    // 1. Queda durante o primeiro bloco
    @Test
    fun dropDuringFirstChunkResumesAndVerifies() {
        val root = createTempDirectory("transfer-drop-first")
        val network = TestNetwork()
        val sender = newDevice("sender", root, network)
        val receiver = newDevice("receiver", root, network)
        link(sender, receiver)
        val bytes = payload()
        val item = fileItem(sender, bytes)
        val sha = item.blobId

        dropAllAfterBlobs(network, sender.id, deliverCount = 1)
        publishFrom(sender, item)

        assertFalse(receiver.blobs.exists(sha))
        assertFalse(sender.state.outgoing(receiver.id, sha)?.verified == true)
        assertNotNull(receiver.state.incoming(sha))

        network.transform = null
        kotlinx.coroutines.runBlocking { receiver.relay.pollOnce() }

        assertReceiverValidated(receiver, sha, bytes)
        assertSenderVerified(sender, receiver.id, item.itemId, sha)
        assertEquals(sha, Files.list(receiver.blobs.dir).use { s -> s.toList().single().fileName.toString() })
        assertNotNull(receiver.clipboard.findItem(item.itemId))
    }

    // 2. Queda após 80% do arquivo
    @Test
    fun dropAfterMostOfTheFileResumesOnlyMissingChunks() {
        val root = createTempDirectory("transfer-drop-80")
        val network = TestNetwork()
        val sender = newDevice("sender", root, network)
        val receiver = newDevice("receiver", root, network)
        link(sender, receiver)
        val bytes = payload(8 * chunk)
        val item = fileItem(sender, bytes)
        val sha = item.blobId

        dropAllAfterBlobs(network, sender.id, deliverCount = 7)
        publishFrom(sender, item)
        assertFalse(receiver.blobs.exists(sha))
        assertEquals(7L * chunk, receiver.state.incoming(sha)?.receivedBytes)

        network.transform = null
        val before = blobFrames(network, sender.id).size
        kotlinx.coroutines.runBlocking { receiver.relay.pollOnce() }
        val after = blobFrames(network, sender.id).size

        assertReceiverValidated(receiver, sha, bytes)
        assertSenderVerified(sender, receiver.id, item.itemId, sha)
        assertEquals(1, after - before, "only the missing chunk should be retransmitted")
    }

    // 3. Reinicialização do remetente
    @Test
    fun senderRestartKeepsConfirmedProgressAndResumes() {
        val root = createTempDirectory("transfer-sender-restart")
        val network = TestNetwork()
        val sender = newDevice("sender", root, network)
        val receiver = newDevice("receiver", root, network)
        link(sender, receiver)
        val bytes = payload(8 * chunk)
        val item = fileItem(sender, bytes)
        val sha = item.blobId

        dropAllAfterBlobs(network, sender.id, deliverCount = 4)
        publishFrom(sender, item)
        assertFalse(receiver.blobs.exists(sha))
        sender.relay.stop()
        sender.state.close()
        network.remove(sender.id)

        val restarted = newDevice("sender", root, network)
        restarted.db.addPairedDevice(receiver.id)
        receiver.db.addPairedDevice(restarted.id)
        network.transform = null
        val before = blobFrames(network, sender.id).size
        kotlinx.coroutines.runBlocking { receiver.relay.pollOnce() }
        val after = blobFrames(network, restarted.id).size

        assertReceiverValidated(receiver, sha, bytes)
        assertSenderVerified(restarted, receiver.id, item.itemId, sha)
        assertTrue(after - before <= 4, "resume must not resend the whole 8-chunk file (sent ${after - before})")
    }

    // 4. Reinicialização do destinatário
    @Test
    fun receiverRestartKeepsPartialProgressAndResumes() {
        val root = createTempDirectory("transfer-receiver-restart")
        val network = TestNetwork()
        val sender = newDevice("sender", root, network)
        val receiver = newDevice("receiver", root, network)
        link(sender, receiver)
        val bytes = payload(8 * chunk)
        val item = fileItem(sender, bytes)
        val sha = item.blobId

        dropAllAfterBlobs(network, sender.id, deliverCount = 7)
        publishFrom(sender, item)
        assertFalse(receiver.blobs.exists(sha))
        receiver.relay.stop()
        receiver.state.close()
        network.remove(receiver.id)

        val restarted = newDevice("receiver", root, network)
        restarted.db.addPairedDevice(sender.id)
        sender.db.addPairedDevice(restarted.id)
        assertTrue(
            restarted.state.incoming(sha)?.receivedBytes!! >= 4L * chunk,
            "durable metadata must preserve most of the partial progress"
        )
        network.transform = null
        kotlinx.coroutines.runBlocking { restarted.relay.pollOnce() }

        assertReceiverValidated(restarted, sha, bytes)
        assertSenderVerified(sender, restarted.id, item.itemId, sha)
    }

    // 5. Reinicialização do Hub
    @Test
    fun hubLossDoesNotConfirmDeliveryAndCatchUpRecovers() {
        val root = createTempDirectory("transfer-hub-restart")
        val network = TestNetwork()
        val sender = newDevice("sender", root, network)
        val receiver = newDevice("receiver", root, network)
        link(sender, receiver)
        val bytes = payload(4 * chunk)
        val item = fileItem(sender, bytes)
        val sha = item.blobId

        // Hub accepts frames but loses its queue on restart before delivery.
        network.transform = { _, _, _, _ -> Action.Drop }
        publishFrom(sender, item)
        assertFalse(receiver.blobs.exists(sha))
        assertFalse(sender.state.outgoing(receiver.id, sha)?.verified == true)
        assertFalse(sender.state.outgoingItem(receiver.id, item.itemId)?.verified == true)
        assertTrue(sender.state.allOutgoing().all { it.targetDeviceId == receiver.id },
            "hub is transport, never the final recipient")

        network.frames.clear()
        network.transform = null
        kotlinx.coroutines.runBlocking { receiver.relay.pollOnce() }

        assertReceiverValidated(receiver, sha, bytes)
        assertSenderVerified(sender, receiver.id, item.itemId, sha)
    }

    // 6. Blocos duplicados
    @Test
    fun duplicateChunksAreIdempotent() {
        val root = createTempDirectory("transfer-duplicates")
        val network = TestNetwork()
        val sender = newDevice("sender", root, network)
        val receiver = newDevice("receiver", root, network)
        link(sender, receiver)
        val bytes = payload(4 * chunk)
        val item = fileItem(sender, bytes)
        val sha = item.blobId

        var duplicating = false
        network.transform = { from, to, kind, payload ->
            if (!duplicating && from == sender.id && kind == RelayClipboard.KIND_BLOB) {
                duplicating = true
                network.sendNow(from, to, kind, payload)
                network.sendNow(from, to, kind, payload)
                duplicating = false
                Action.Drop // already delivered twice manually
            } else {
                Action.Pass
            }
        }
        publishFrom(sender, item)
        assertReceiverValidated(receiver, sha, bytes)
        assertSenderVerified(sender, receiver.id, item.itemId, sha)
        assertEquals(1, Files.list(receiver.blobs.dir).use { it.toList().size })
        assertEquals(1, receiver.clipboard.listSince(0L, 100).items.count { it.itemId == item.itemId })

        // Replaying a captured chunk after VERIFIED must re-ack without rewriting.
        val captured = blobFrames(network, sender.id).first()
        assertTrue(network.sendNow(captured.from, captured.to, captured.kind, captured.payload))
        assertReceiverValidated(receiver, sha, bytes)
    }

    // 7. Blocos fora de ordem
    @Test
    fun outOfOrderChunksNeverValidateFromFileLengthAlone() {
        val root = createTempDirectory("transfer-out-of-order")
        val network = TestNetwork()
        val sender = newDevice("sender", root, network)
        val receiver = newDevice("receiver", root, network)
        link(sender, receiver)
        val bytes = payload(4 * chunk)
        val item = fileItem(sender, bytes)
        val sha = item.blobId

        val buffered = ArrayList<Pair<String, String>>()
        var earlyValidation = false
        var deliveredChunks = 0
        network.transform = { _, to, kind, payload ->
            if (kind == RelayClipboard.KIND_BLOB) {
                buffered += kind to payload
                Action.Drop
            } else if (kind == RelayClipboard.KIND_ITEM) {
                // Reverse order: the last chunk writes the tail first and makes
                // the temp file length equal total while earlier gaps exist.
                for ((bufferedKind, bufferedPayload) in buffered.reversed()) {
                    network.sendNow(sender.id, to, bufferedKind, bufferedPayload)
                    deliveredChunks++
                    if (deliveredChunks < buffered.size && receiver.blobs.exists(sha)) {
                        earlyValidation = true
                    }
                }
                buffered.clear()
                Action.Pass
            } else {
                Action.Pass
            }
        }
        publishFrom(sender, item)

        assertFalse(earlyValidation, "a full temp file length must not validate missing chunks")
        assertReceiverValidated(receiver, sha, bytes)
        assertSenderVerified(sender, receiver.id, item.itemId, sha)
        assertNotNull(receiver.clipboard.findItem(item.itemId))
    }

    // 8. Bloco intermediário ausente
    @Test
    fun missingMiddleChunkIsRequestedAlone() {
        val root = createTempDirectory("transfer-missing-middle")
        val network = TestNetwork()
        val sender = newDevice("sender", root, network)
        val receiver = newDevice("receiver", root, network)
        link(sender, receiver)
        val bytes = payload(8 * chunk)
        val item = fileItem(sender, bytes)
        val sha = item.blobId
        val missingOffset = 2L * chunk

        var dropped = false
        network.transform = { _, _, kind, payload ->
            val dropThis = if (!dropped && kind == RelayClipboard.KIND_BLOB) {
                val frame = Json { ignoreUnknownKeys = true }.decodeFromString(
                    RelayClipBlobFrame.serializer(), payload
                )
                frame.offset == missingOffset
            } else {
                false
            }
            if (dropThis) {
                dropped = true
                Action.Drop
            } else {
                Action.Pass
            }
        }
        publishFrom(sender, item)

        assertTrue(dropped)
        assertFalse(receiver.blobs.exists(sha))
        val missing = receiver.state.missingIncomingRanges(sha)
        assertEquals(listOf(ByteRange(missingOffset, missingOffset + chunk)), missing)
        assertNotNull(receiver.state.pendingItem(item.itemId))
        assertFalse(sender.state.outgoing(receiver.id, sha)?.verified == true)

        network.transform = null
        val before = blobFrames(network, sender.id).size
        kotlinx.coroutines.runBlocking { receiver.relay.pollOnce() }
        val after = blobFrames(network, sender.id).size

        assertEquals(1, after - before, "catch-up must resend only the missing interval")
        assertReceiverValidated(receiver, sha, bytes)
        assertSenderVerified(sender, receiver.id, item.itemId, sha)
        assertNull(receiver.state.pendingItem(item.itemId))
        assertNotNull(receiver.clipboard.findItem(item.itemId))
    }

    // 9. Conteúdo corrompido
    @Test
    fun corruptedContentIsRejectedThenRecovered() {
        val root = createTempDirectory("transfer-corrupt")
        val network = TestNetwork()
        val sender = newDevice("sender", root, network)
        val receiver = newDevice("receiver", root, network)
        link(sender, receiver)
        val bytes = payload(1024)
        val item = fileItem(sender, bytes)
        val sha = item.blobId
        val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
        var corrupted = false
        network.transform = { from, _, kind, payload ->
            if (!corrupted && from == sender.id && kind == RelayClipboard.KIND_BLOB) {
                corrupted = true
                val frame = json.decodeFromString(RelayClipBlobFrame.serializer(), payload)
                val raw = Base64.getDecoder().decode(frame.data)
                raw[0] = (raw[0].toInt() xor 0xff).toByte()
                val mutated = frame.copy(data = Base64.getEncoder().encodeToString(raw))
                Action.Replace(json.encodeToString(RelayClipBlobFrame.serializer(), mutated))
            } else {
                Action.Pass
            }
        }
        publishFrom(sender, item)

        assertTrue(corrupted)
        assertFalse(receiver.blobs.exists(sha))
        assertFalse(receiver.state.incoming(sha)?.verified == true)
        assertEquals(emptyList(), receiver.state.incomingRanges(sha))
        assertFalse(sender.state.outgoing(receiver.id, sha)?.verified == true)
        assertTrue(receiver.state.missingIncomingRanges(sha).isNotEmpty())

        network.transform = null
        kotlinx.coroutines.runBlocking { receiver.relay.pollOnce() }

        assertReceiverValidated(receiver, sha, bytes)
        assertSenderVerified(sender, receiver.id, item.itemId, sha)
        assertNotNull(receiver.clipboard.findItem(item.itemId))
    }

    // 10. SHA-256 incorreto
    @Test
    fun wrongExpectedShaIsNeverPresentedAsValid() {
        val root = createTempDirectory("transfer-wrong-sha")
        val network = TestNetwork()
        val receiver = newDevice("receiver", root, network)
        network.transform = { _, _, kind, _ ->
            if (kind == RelayClipboard.KIND_ACK) Action.Drop else Action.Pass
        }
        val content = payload(1024, seed = 3)
        val wrongSha = receiver.blobs.sha256("different content".toByteArray())
        val payload = Json { encodeDefaults = true }.encodeToString(
            RelayClipBlobFrame.serializer(),
            RelayClipBlobFrame(
                blobId = wrongSha,
                offset = 0L,
                total = content.size.toLong(),
                data = Base64.getEncoder().encodeToString(content),
                transferId = wrongSha,
                chunkSize = chunk,
                protocol = TRANSFER_PROTOCOL_VERSION
            )
        )
        val frame = RelayFrameDto(
            fromDeviceId = "sender",
            toDeviceId = receiver.id,
            kind = RelayClipboard.KIND_BLOB,
            payload = payload
        )
        assertFalse(receiver.relay.handle(frame), "invalid frame must report explicit failure")
        assertFalse(receiver.blobs.exists(wrongSha))
        assertFalse(receiver.state.incoming(wrongSha)?.verified == true)
        assertFalse(receiver.state.isIncomingComplete(wrongSha))
        assertFalse(receiver.state.missingIncomingRanges(wrongSha).isEmpty())

        val malformed = frame.copy(payload = payload.replace(wrongSha, "not-a-sha"))
        assertFalse(receiver.relay.handle(malformed))
        assertFalse(receiver.relay.handle(frame.copy(kind = "unknown")))
    }

    // 11. Confirmação final perdida
    @Test
    fun lostFinalConfirmationIsRecoveredByQueryWithoutResendingContent() {
        val root = createTempDirectory("transfer-lost-ack")
        val network = TestNetwork()
        val sender = newDevice("sender", root, network)
        val receiver = newDevice("receiver", root, network)
        link(sender, receiver)
        val bytes = payload(4 * chunk)
        val item = fileItem(sender, bytes)
        val sha = item.blobId

        network.transform = { from, _, kind, _ ->
            if (from == receiver.id && kind == RelayClipboard.KIND_ACK) Action.Drop else Action.Pass
        }
        publishFrom(sender, item)

        assertTrue(receiver.blobs.exists(sha))
        assertNotNull(receiver.clipboard.findItem(item.itemId))
        assertFalse(sender.state.outgoing(receiver.id, sha)?.verified == true)
        assertFalse(sender.state.outgoingItem(receiver.id, item.itemId)?.verified == true)

        network.transform = null
        val beforeBlobs = blobFrames(network, sender.id).size
        kotlinx.coroutines.runBlocking { sender.relay.pollOnce() }
        val afterBlobs = blobFrames(network, sender.id).size

        assertSenderVerified(sender, receiver.id, item.itemId, sha)
        assertEquals(beforeBlobs, afterBlobs, "status query must not resend the file")
    }

    // 12. Destinatário que já possui o arquivo
    @Test
    fun recipientThatAlreadyHasContentCausesNoRetransmission() {
        val root = createTempDirectory("transfer-already-has")
        val network = TestNetwork()
        val sender = newDevice("sender", root, network)
        val receiver = newDevice("receiver", root, network)
        link(sender, receiver)
        val bytes = payload(4 * chunk)
        val item = fileItem(sender, bytes)
        val sha = item.blobId

        // Receiver obtained and validated the content earlier (another lane/device).
        receiver.blobs.put(bytes, sha).getOrThrow()
        receiver.state.noteIncomingValidated(sha, bytes.size.toLong(), chunk)
        // Receiver announces its verified content in catch-up before the send.
        kotlinx.coroutines.runBlocking { receiver.relay.pollOnce() }
        assertEquals(TransferDeliveryState.VERIFIED, sender.state.outgoing(receiver.id, sha)?.state)

        network.frames.clear()
        publishFrom(sender, item)

        assertEquals(0, blobFrames(network, sender.id).size, "already validated content must not be retransmitted")
        assertSenderVerified(sender, receiver.id, item.itemId, sha)
        assertNotNull(receiver.clipboard.findItem(item.itemId))
    }

    // 13. Três dispositivos, dois concluídos e um pendente
    @Test
    fun perRecipientStateKeepsTwoCompletedAndOnePending() {
        val root = createTempDirectory("transfer-three")
        val network = TestNetwork()
        val sender = newDevice("sender", root, network)
        val b = newDevice("b", root, network)
        val c = newDevice("c", root, network)
        link(sender, b)
        link(sender, c)
        val bytes = payload(4 * chunk)
        val item = fileItem(sender, bytes)
        val sha = item.blobId

        network.transform = { _, to, _, _ -> if (to == "c") Action.Drop else Action.Pass }
        publishFrom(sender, item)

        assertReceiverValidated(b, sha, bytes)
        assertSenderVerified(sender, b.id, item.itemId, sha)
        assertFalse(c.blobs.exists(sha))
        assertFalse(sender.state.outgoing(c.id, sha)?.verified == true)
        assertFalse(sender.state.outgoingItem(c.id, item.itemId)?.verified == true)
        assertNotNull(b.clipboard.findItem(item.itemId))
        assertNull(c.clipboard.findItem(item.itemId))

        network.transform = null
        kotlinx.coroutines.runBlocking { c.relay.pollOnce() }
        assertReceiverValidated(c, sha, bytes)
        assertSenderVerified(sender, c.id, item.itemId, sha)
        assertTrue(sender.state.outgoingForTarget(b.id).all { it.verified })
        assertTrue(sender.state.outgoingForTarget(c.id).all { it.verified })
    }

    // 14. Falha de escrita no SQLite (cursor do clipboard)
    @Test
    fun cursorWriteFailureDoesNotAdvanceMemory() {
        val root = createTempDirectory("clipboard-cursor-failure")
        val db = Database(root.resolve("atena.db")).also { it.init("token", "dev") }
        val blobs = BlobStore(root)
        val clipboard = ClipboardService(db, blobs)
        val config = Config(
            loopbackPort = 0, lanPort = 0, dataDir = root, tokenOverride = null,
            hubUrl = null, hubToken = null, deviceName = "dev", deviceIdOverride = "dev",
            disableMdns = true, notificationsEnabled = false
        )
        var fail = true
        var persistedCalls = 0
        val sync = ClipboardSync(
            database = db,
            peers = PeerRegistry(),
            clipboard = clipboard,
            blobs = blobs,
            applier = null,
            config = config,
            scope = CoroutineScope(Dispatchers.Unconfined),
            transferState = TransferStateStore(root.resolve("state.json")),
            persistCursor = { peer, cursor, stream ->
                persistedCalls++
                if (fail) error("sqlite write failed")
                db.setPeerPullCursor(peer, cursor, stream)
            }
        )
        assertFailsWith<IllegalStateException> { sync.rememberCursor("peer-1", 5L) }
        assertEquals(0L, sync.cursorFor("peer-1"), "memory cursor must not get ahead of durable cursor")
        assertEquals(0L, db.peerPullCursor("peer-1", SyncStreams.CLIPBOARD))

        fail = false
        sync.rememberCursor("peer-1", 5L)
        assertEquals(5L, sync.cursorFor("peer-1"))
        assertEquals(5L, db.peerPullCursor("peer-1", SyncStreams.CLIPBOARD))
        assertEquals(2, persistedCalls)
    }

    // 16. Limpeza automática durante transferência
    @Test
    fun blobCollectionKeepsBlobsNeededByPendingTransfers() {
        val root = createTempDirectory("blob-gc-protection")
        val blobs = BlobStore(root)
        val state = TransferStateStore(root.resolve("transfer-state.json"))
        blobs.addReferenceProvider { state.protectedBlobIds() }

        val outgoingBytes = payload(2048, seed = 1)
        val outgoingSha = blobs.put(outgoingBytes).getOrThrow()
        state.ensureOutgoing("peer", outgoingSha, outgoingBytes.size.toLong(), chunk)
        blobs.collect(referenced = emptySet(), orphanGraceMs = 0L)
        assertTrue(blobs.exists(outgoingSha), "outgoing transfer must protect its source blob")

        val pendingBytes = payload(2048, seed = 2)
        val pendingSha = blobs.put(pendingBytes).getOrThrow()
        state.putPendingItem(
            ClipboardItemDto(
                itemId = "pending-1",
                kind = "files",
                blobId = pendingSha,
                originDeviceId = "peer",
                blobs = listOf(ClipboardBlobDto(pendingSha))
            ),
            fromDeviceId = "peer"
        )
        blobs.collect(referenced = emptySet(), orphanGraceMs = 0L)
        assertTrue(blobs.exists(pendingSha), "pending relay item must protect its payload")

        val failedBytes = payload(2048, seed = 3)
        val failedSha = blobs.put(failedBytes).getOrThrow()
        state.recordFailedItem(
            "peer",
            ClipboardItemDto(
                itemId = "failed-1",
                kind = "files",
                blobId = failedSha,
                originDeviceId = "peer",
                blobs = listOf(ClipboardBlobDto(failedSha))
            ),
            attempts = 20,
            error = "unavailable",
            now = 1000L
        )
        blobs.collect(referenced = emptySet(), orphanGraceMs = 0L)
        assertTrue(blobs.exists(failedSha), "recoverable clipboard failure must protect its payload")

        state.markOutgoingVerified("peer", outgoingSha)
        blobs.collect(referenced = emptySet(), orphanGraceMs = 0L)
        assertFalse(blobs.exists(outgoingSha), "verified transfer no longer needs protection")
        assertTrue(blobs.exists(pendingSha))
        assertTrue(blobs.exists(failedSha))
    }

    // 17. Clipboard recebendo novos itens enquanto um arquivo está suspenso
    @Test
    fun newClipboardItemsAdvanceWhileAFileIsSuspendedAndFailureCanRecover() {
        val root = createTempDirectory("clipboard-suspended")
        val bytes = payload(4096, seed = 9)
        val sha = Json { encodeDefaults = true }.let { _ ->
            java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
                .joinToString("") { "%02x".format(it) }
        }
        val itemA = ClipboardItemDto(
            itemId = "item-a",
            kind = "files",
            blobId = sha,
            fileName = "a.bin",
            mimeType = "application/octet-stream",
            sizeBytes = bytes.size.toLong(),
            originDeviceId = "peer-origin",
            originName = "peer",
            createdAt = 10L,
            blobs = listOf(ClipboardBlobDto(sha, "a.bin", "application/octet-stream", bytes.size.toLong())),
            syncSeq = 1L
        )
        val itemB = ClipboardItemDto(
            itemId = "item-b",
            kind = "text",
            text = "new item while file is suspended",
            originDeviceId = "peer-origin",
            originName = "peer",
            createdAt = 20L,
            syncSeq = 2L
        )
        var serveBlob = false
        val json = Json { encodeDefaults = true }
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v1/clipboard") { exchange ->
            val query = exchange.requestURI.query.orEmpty()
            val since = Regex("since=(\\d+)").find(query)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
            val items = listOf(itemA, itemB).filter { it.syncSeq > since }
            val body = json.encodeToString(
                ClipboardItemsResponse.serializer(),
                ClipboardItemsResponse(items = items, nextSince = items.lastOrNull()?.syncSeq ?: since)
            ).toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.createContext("/v1/blobs/") { exchange ->
            val id = exchange.requestURI.path.substringAfter("/v1/blobs/")
            if (serveBlob && id == sha) {
                exchange.responseHeaders.add("Content-Type", "application/octet-stream")
                exchange.sendResponseHeaders(200, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            } else {
                exchange.sendResponseHeaders(404, -1)
                exchange.close()
            }
        }
        server.executor = Executors.newSingleThreadExecutor()
        server.start()
        try {
            var now = 1_000_000L
            val db = Database(root.resolve("atena.db")).also { it.init("token", "local") }
            val blobs = BlobStore(root)
            val clipboard = ClipboardService(db, blobs, history = 100, maxBytes = 64L * 1024 * 1024)
            val state = TransferStateStore(root.resolve("transfer-state.json"), clock = { now })
            val config = Config(
                loopbackPort = 0, lanPort = 0, dataDir = root, tokenOverride = null,
                hubUrl = null, hubToken = null, deviceName = "local", deviceIdOverride = "local",
                disableMdns = true, clipboardEnabled = true, clipboardHistory = 100,
                clipboardAutoApply = false, notificationsEnabled = false
            )
            val peers = PeerRegistry()
            val port = server.address.port
            peers.upsert(
                DiscoveredPeer(
                    deviceId = "peer-1",
                    deviceName = "peer",
                    host = "127.0.0.1",
                    port = port
                )
            )
            val sync = ClipboardSync(
                database = db,
                peers = peers,
                clipboard = clipboard,
                blobs = blobs,
                applier = null,
                config = config,
                scope = CoroutineScope(Dispatchers.Unconfined),
                transferState = state,
                clock = { now }
            )
            kotlinx.coroutines.runBlocking {
                // The attempt limit is preserved; on reaching it the file is
                // suspended without blocking the next item of the same batch.
                repeat(20) { sync.pullAll() }
            }
            assertTrue(clipboard.listSince(0L, 100).items.any { it.text.contains("new item") })
            val failed = state.failedItems("peer-1")
            assertEquals(1, failed.size)
            assertEquals("item-a", failed.single().item.itemId)
            assertEquals(2L, db.peerPullCursor("peer-1", SyncStreams.CLIPBOARD))
            assertEquals(2L, sync.cursorFor("peer-1"))

            // The suspended item remains recoverable and is retried separately.
            serveBlob = true
            now = failed.single().nextRetryAt + 1
            kotlinx.coroutines.runBlocking { sync.pullAll() }
            assertTrue(blobs.exists(sha))
            assertTrue(clipboard.listSince(0L, 100).items.any { it.itemId == "item-a" })
            assertTrue(state.failedItems("peer-1").isEmpty())
        } finally {
            server.stop(0)
        }
    }

    // 18. Troca entre LAN e Hub durante transferência
    @Test
    fun laneSwitchFromHubToLanCompletesWithoutRetransmittingContent() {
        val root = createTempDirectory("transfer-lane-switch")
        val network = TestNetwork()
        val sender = newDevice("sender", root, network)
        val receiver = newDevice("receiver", root, network)
        link(sender, receiver)
        val bytes = payload(8 * chunk)
        val item = fileItem(sender, bytes)
        val sha = item.blobId

        dropAllAfterBlobs(network, sender.id, deliverCount = 2)
        publishFrom(sender, item)
        assertNotNull(receiver.state.incoming(sha))
        val stagingTemp = receiver.config.dataDir.resolve("relay-incoming/${sha}.part")
        assertTrue(Files.isRegularFile(stagingTemp))
        assertFalse(receiver.blobs.exists(sha))

        // Direct LAN delivers the complete validated content and item while
        // the Hub transfer had a partial staging file.
        receiver.blobs.put(bytes, sha).getOrThrow()
        receiver.state.noteIncomingValidated(sha, bytes.size.toLong(), chunk)
        receiver.clipboard.publish(item.copy(text = ""))
        network.transform = null
        val before = blobFrames(network, sender.id).size
        kotlinx.coroutines.runBlocking { receiver.relay.pollOnce() }
        val after = blobFrames(network, sender.id).size

        assertEquals(before, after, "Hub lane must observe LAN validation without resending payload")
        assertReceiverValidated(receiver, sha, bytes)
        assertSenderVerified(sender, receiver.id, item.itemId, sha)
        assertFalse(Files.exists(stagingTemp), "stale partial staging must be cleaned after validation")
    }

    // 19. Reinicialização com arquivo temporário parcialmente recebido
    @Test
    fun restartWithPartialTempNeverTrustsFileLength() {
        val root = createTempDirectory("transfer-partial-temp-restart")
        val network = TestNetwork()
        val sender = newDevice("sender", root, network)
        val receiver = newDevice("receiver", root, network)
        link(sender, receiver)
        val bytes = payload(8 * chunk)
        val item = fileItem(sender, bytes)
        val sha = item.blobId

        dropAllAfterBlobs(network, sender.id, deliverCount = 4)
        publishFrom(sender, item)
        assertEquals(4L * chunk, receiver.state.incoming(sha)?.receivedBytes)
        val temp = receiver.config.dataDir.resolve("relay-incoming/${sha}.part")
        assertEquals(4L * chunk, Files.size(temp))

        // Simulate an abrupt stop whose stale temp file is longer than the
        // trusted intervals (e.g. sparse/holey writes before metadata flush).
        java.io.RandomAccessFile(temp.toFile(), "rw").use { raf ->
            raf.setLength(7L * chunk)
        }
        receiver.relay.stop()
        receiver.state.close()
        network.remove(receiver.id)

        val restarted = newDevice("receiver", root, network)
        restarted.db.addPairedDevice(sender.id)
        sender.db.addPairedDevice(restarted.id)
        val recovered = restarted.state.incoming(sha)!!
        assertEquals(4L * chunk, recovered.receivedBytes, "metadata intervals, not temp length, are trusted")
        assertEquals(listOf(ByteRange(4L * chunk, 8L * chunk)), restarted.state.missingIncomingRanges(sha))

        network.transform = null
        val before = blobFrames(network, sender.id).size
        kotlinx.coroutines.runBlocking { restarted.relay.pollOnce() }
        val after = blobFrames(network, sender.id).size

        assertEquals(4, after - before, "only the unproven intervals should be requested")
        assertReceiverValidated(restarted, sha, bytes)
        assertSenderVerified(sender, restarted.id, item.itemId, sha)
        assertFalse(Files.exists(temp))
    }

    // 20. Repetição da mesma transferência sem duplicação de conteúdo
    @Test
    fun repeatingSameTransferDoesNotDuplicateContentOrRetransmit() {
        val root = createTempDirectory("transfer-repeat")
        val network = TestNetwork()
        val sender = newDevice("sender", root, network)
        val receiver = newDevice("receiver", root, network)
        link(sender, receiver)
        val bytes = payload(4 * chunk)
        val item = fileItem(sender, bytes)
        val sha = item.blobId

        publishFrom(sender, item)
        assertSenderVerified(sender, receiver.id, item.itemId, sha)
        val firstBlobFrames = blobFrames(network, sender.id).size
        assertEquals(4, firstBlobFrames)

        publishFrom(sender, item)
        assertEquals(firstBlobFrames, blobFrames(network, sender.id).size, "verified delivery must not resend chunks")
        assertEquals(1, Files.list(receiver.blobs.dir).use { it.toList().size })
        assertEquals(1, receiver.clipboard.listSince(0L, 100).items.count { it.itemId == item.itemId })
        assertReceiverValidated(receiver, sha, bytes)
    }


    // --- Auditoria complementar: integridade, durabilidade e retenção ------

    @Test
    fun corruptExistingBlobIsReplacedByPutAndPutStream() {
        val root = createTempDirectory("blob-corrupt-replace")
        val blobs = BlobStore(root)
        val bytes = payload(4096, seed = 11)
        val sha = blobs.put(bytes, blobs.sha256(bytes)).getOrThrow()
        val file = blobs.path(sha)!!

        fun corrupt() {
            Files.write(file, ByteArray(bytes.size) { 0x2A })
            Files.setLastModifiedTime(file, java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis() + 5000))
        }

        corrupt()
        assertFalse(blobs.verify(sha))
        assertFalse(blobs.isIntact(sha))
        assertEquals(sha, blobs.put(bytes, sha).getOrThrow())
        assertTrue(blobs.verify(sha))
        assertTrue(blobs.isIntact(sha))

        corrupt()
        assertFalse(blobs.isIntact(sha))
        assertEquals(
            sha,
            blobs.putStream(java.io.ByteArrayInputStream(bytes), sha).getOrThrow()
        )
        assertTrue(blobs.verify(sha))
        assertTrue(blobs.isIntact(sha))
    }

    @Test
    fun verifiedIncomingFileCorruptedLaterIsDetectedAndRecovered() {
        val root = createTempDirectory("transfer-corrupt-after-verify")
        val network = TestNetwork()
        val sender = newDevice("sender", root, network)
        val receiver = newDevice("receiver", root, network)
        link(sender, receiver)
        val bytes = payload(4 * chunk, seed = 13)
        val item = fileItem(sender, bytes)
        val sha = item.blobId

        publishFrom(sender, item)
        assertReceiverValidated(receiver, sha, bytes)
        assertSenderVerified(sender, receiver.id, item.itemId, sha)
        val initialBlobs = blobFrames(network, sender.id).size

        val file = receiver.blobs.path(sha)!!
        Files.write(file, ByteArray(bytes.size) { 0x33 })
        Files.setLastModifiedTime(file, java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis() + 5000))
        assertFalse(receiver.blobs.isIntact(sha))

        // Block the repair payload so the invalidation itself is observable.
        network.transform = { from, _, kind, _ ->
            if (from == sender.id && kind == RelayClipboard.KIND_BLOB) Action.Drop else Action.Pass
        }
        kotlinx.coroutines.runBlocking { receiver.relay.pollOnce() }
        assertFalse(receiver.state.incoming(sha)?.verified == true)
        assertFalse(sender.state.outgoing(receiver.id, sha)?.verified == true)
        assertTrue(receiver.state.missingIncomingRanges(sha).isNotEmpty())
        assertTrue(blobFrames(network, sender.id).size > initialBlobs, "sender must be asked to resend")

        network.transform = null
        val before = blobFrames(network, sender.id).size
        kotlinx.coroutines.runBlocking { receiver.relay.pollOnce() }
        val after = blobFrames(network, sender.id).size

        assertTrue(after > before)
        assertReceiverValidated(receiver, sha, bytes)
        assertSenderVerified(sender, receiver.id, item.itemId, sha)
        assertTrue(receiver.blobs.isIntact(sha))
    }

    @Test
    fun persistenceFailureBeforeFinalAckPreventsFalseVerificationAndRecovers() {
        val root = createTempDirectory("transfer-persist-before-ack")
        val network = TestNetwork()
        val sender = newDevice("sender", root, network)
        val receiver = newDevice("receiver", root, network)
        link(sender, receiver)
        val bytes = payload(4 * chunk, seed = 17)
        val item = fileItem(sender, bytes)
        val sha = item.blobId
        val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

        receiver.failStateWrites = true
        publishFrom(sender, item)

        assertTrue(receiver.blobs.exists(sha))
        assertTrue(receiver.blobs.verify(sha))
        assertFalse(receiver.state.incoming(sha)?.verified == true)
        assertFalse(sender.state.outgoing(receiver.id, sha)?.verified == true)
        assertFalse(sender.state.outgoingItem(receiver.id, item.itemId)?.verified == true)
        val falseVerifiedAck = network.frames
            .filter { it.from == receiver.id && it.kind == RelayClipboard.KIND_ACK }
            .any { frame ->
                runCatching {
                    json.decodeFromString(RelayClipAckFrame.serializer(), frame.payload).status ==
                        RelayClipAckFrame.STATUS_VERIFIED
                }.getOrDefault(false)
            }
        assertFalse(falseVerifiedAck, "VERIFIED must never be sent before durable persistence")
        assertTrue(sender.state.outgoing(receiver.id, sha)?.confirmedRanges.orEmpty().isEmpty())

        receiver.failStateWrites = false
        val before = blobFrames(network, sender.id).size
        kotlinx.coroutines.runBlocking { receiver.relay.pollOnce() }
        val after = blobFrames(network, sender.id).size

        assertEquals(before, after, "validated local blob must not be downloaded again")
        assertReceiverValidated(receiver, sha, bytes)
        assertSenderVerified(sender, receiver.id, item.itemId, sha)
    }

    @Test
    fun persistenceFailureWhileReceivingWithholdsProgressAck() {
        val root = createTempDirectory("transfer-persist-receiving")
        val network = TestNetwork()
        val sender = newDevice("sender", root, network)
        val receiver = newDevice("receiver", root, network)
        link(sender, receiver)
        val bytes = payload(6 * chunk, seed = 19)
        val item = fileItem(sender, bytes)
        val sha = item.blobId

        receiver.failStateWrites = true
        publishFrom(sender, item)

        assertFalse(receiver.state.incoming(sha)?.verified == true)
        assertFalse(sender.state.outgoing(receiver.id, sha)?.verified == true)
        assertTrue(
            sender.state.outgoing(receiver.id, sha)?.confirmedRanges.orEmpty().isEmpty(),
            "receiver progress that failed to persist must not be acknowledged"
        )
        // A fresh store sees nothing durable for the failed receiver writes.
        val reopened = TransferStateStore(receiver.dir.resolve("transfer-state.json"))
        assertNull(reopened.incoming(sha))
        reopened.close()

        receiver.failStateWrites = false
        kotlinx.coroutines.runBlocking { receiver.relay.pollOnce() }
        assertReceiverValidated(receiver, sha, bytes)
        assertSenderVerified(sender, receiver.id, item.itemId, sha)
    }

    @Test
    fun ackWrongDeviceFutureProtocolAndDuplicatesAreHandledStrictly() {
        val root = createTempDirectory("transfer-ack-validation")
        val network = TestNetwork()
        val sender = newDevice("sender", root, network)
        val receiver = newDevice("receiver", root, network)
        link(sender, receiver)
        val bytes = payload(4 * chunk, seed = 23)
        val item = fileItem(sender, bytes)
        val sha = item.blobId
        val json = Json { encodeDefaults = true }

        network.transform = { from, _, kind, _ ->
            if (from == receiver.id && kind == RelayClipboard.KIND_ACK) Action.Drop else Action.Pass
        }
        publishFrom(sender, item)
        assertReceiverValidated(receiver, sha, bytes)
        assertFalse(sender.state.outgoing(receiver.id, sha)?.verified == true)

        fun encode(ack: RelayClipAckFrame): String =
            json.encodeToString(RelayClipAckFrame.serializer(), ack)

        val valid = RelayClipAckFrame(
            destinationDeviceId = receiver.id,
            sourceDeviceId = sender.id,
            itemId = item.itemId,
            blobId = sha,
            sha256 = sha,
            size = bytes.size.toLong(),
            transferId = sha,
            protocol = TRANSFER_PROTOCOL_VERSION,
            status = RelayClipAckFrame.STATUS_VERIFIED,
            receivedRanges = listOf(ByteRange(0L, bytes.size.toLong())),
            verifiedBlobs = listOf(sha),
            verifiedItems = listOf(item.itemId)
        )

        // Wrong destination id in the ack body.
        assertFalse(
            network.sendNow(receiver.id, sender.id, RelayClipboard.KIND_ACK, encode(valid.copy(destinationDeviceId = "intruder")))
        )
        // Wrong source id in the ack body.
        assertFalse(
            network.sendNow(receiver.id, sender.id, RelayClipboard.KIND_ACK, encode(valid.copy(sourceDeviceId = "intruder")))
        )
        // Frame coming from a third device while claiming another recipient.
        assertFalse(
            network.sendNow("intruder", sender.id, RelayClipboard.KIND_ACK, encode(valid))
        )
        // Inconsistent transfer id.
        assertFalse(
            network.sendNow(receiver.id, sender.id, RelayClipboard.KIND_ACK, encode(valid.copy(transferId = "other-transfer")))
        )
        // Future protocol version.
        assertFalse(
            network.sendNow(receiver.id, sender.id, RelayClipboard.KIND_ACK, encode(valid.copy(protocol = TRANSFER_PROTOCOL_VERSION + 1)))
        )
        assertFalse(sender.state.outgoing(receiver.id, sha)?.verified == true)
        assertFalse(sender.state.outgoingItem(receiver.id, item.itemId)?.verified == true)

        // Legacy ACK (protocol 1, optional identity fields omitted) is accepted.
        val legacy = RelayClipAckFrame(
            itemId = item.itemId,
            blobId = sha,
            sha256 = sha,
            size = bytes.size.toLong(),
            protocol = 1,
            status = RelayClipAckFrame.STATUS_VERIFIED,
            verifiedBlobs = listOf(sha),
            verifiedItems = listOf(item.itemId)
        )
        assertTrue(network.sendNow(receiver.id, sender.id, RelayClipboard.KIND_ACK, encode(legacy)))
        assertSenderVerified(sender, receiver.id, item.itemId, sha)

        // Duplicate confirmations stay idempotent.
        assertTrue(network.sendNow(receiver.id, sender.id, RelayClipboard.KIND_ACK, encode(valid)))
        assertTrue(network.sendNow(receiver.id, sender.id, RelayClipboard.KIND_ACK, encode(valid)))
        assertSenderVerified(sender, receiver.id, item.itemId, sha)
    }

    @Test
    fun restartAfterWriteBeforeAckRecoversConfirmedStateWithoutResendingContent() {
        val root = createTempDirectory("transfer-restart-before-ack")
        val network = TestNetwork()
        val sender = newDevice("sender", root, network)
        val receiver = newDevice("receiver", root, network)
        link(sender, receiver)
        val bytes = payload(4 * chunk, seed = 29)
        val item = fileItem(sender, bytes)
        val sha = item.blobId

        network.transform = { from, _, kind, _ ->
            if (from == receiver.id && kind == RelayClipboard.KIND_ACK) Action.Drop else Action.Pass
        }
        publishFrom(sender, item)
        assertReceiverValidated(receiver, sha, bytes)
        assertFalse(sender.state.outgoing(receiver.id, sha)?.verified == true)

        receiver.relay.stop()
        receiver.state.close()
        network.remove(receiver.id)

        val restarted = newDevice("receiver", root, network)
        restarted.db.addPairedDevice(sender.id)
        assertTrue(restarted.state.incoming(sha)?.verified == true, "VERIFIED completion must survive restart")
        assertTrue(restarted.blobs.isIntact(sha))
        assertNotNull(restarted.clipboard.findItem(item.itemId))

        network.transform = null
        val before = blobFrames(network, sender.id).size
        kotlinx.coroutines.runBlocking { restarted.relay.pollOnce() }
        val after = blobFrames(network, sender.id).size

        assertEquals(before, after, "receiver already validated content; sender must not resend")
        assertReceiverValidated(restarted, sha, bytes)
        assertSenderVerified(sender, receiver.id, item.itemId, sha)

        // Sender VERIFIED state (blob + item) must also survive restart.
        sender.relay.stop()
        sender.state.close()
        network.remove(sender.id)
        val restartedSender = newDevice("sender", root, network)
        restartedSender.db.addPairedDevice(restarted.id)
        assertSenderVerified(restartedSender, restarted.id, item.itemId, sha)
    }

    @Test
    fun protocolVersionCompatibilityAcceptsLegacyAndRejectsFutureFrames() {
        val root = createTempDirectory("transfer-protocol-compat")
        val network = TestNetwork()
        val sender = newDevice("sender", root, network)
        val receiver = newDevice("receiver", root, network)
        link(sender, receiver)
        val jsonCompact = Json { encodeDefaults = false }

        val bytes = payload(1024, seed = 31)
        val sha = receiver.blobs.sha256(bytes)
        val legacyPayload = jsonCompact.encodeToString(
            RelayClipBlobFrame.serializer(),
            RelayClipBlobFrame(
                blobId = sha,
                offset = 0L,
                total = bytes.size.toLong(),
                data = Base64.getEncoder().encodeToString(bytes)
            )
        )
        assertFalse(legacyPayload.contains("\"protocol\""))
        assertTrue(network.sendNow(sender.id, receiver.id, RelayClipboard.KIND_BLOB, legacyPayload))
        assertTrue(receiver.blobs.verify(sha))
        assertTrue(receiver.state.incoming(sha)?.verified == true)

        val futureBytes = payload(1024, seed = 37)
        val futureSha = receiver.blobs.sha256(futureBytes)
        val futurePayload = Json { encodeDefaults = true }.encodeToString(
            RelayClipBlobFrame.serializer(),
            RelayClipBlobFrame(
                blobId = futureSha,
                offset = 0L,
                total = futureBytes.size.toLong(),
                data = Base64.getEncoder().encodeToString(futureBytes),
                transferId = futureSha,
                chunkSize = chunk,
                protocol = TRANSFER_PROTOCOL_VERSION + 1
            )
        )
        assertFalse(network.sendNow(sender.id, receiver.id, RelayClipboard.KIND_BLOB, futurePayload))
        assertFalse(receiver.blobs.exists(futureSha))

        val legacyCatchUp = """{"sinceClipboard":0,"sinceNotifications":0,"missingBlobs":[]}"""
        assertTrue(network.sendNow(receiver.id, sender.id, RelayClipboard.KIND_CATCHUP, legacyCatchUp))
        val futureCatchUp = """{"sinceClipboard":0,"sinceNotifications":0,"missingBlobs":[],"protocol":99}"""
        assertFalse(network.sendNow(receiver.id, sender.id, RelayClipboard.KIND_CATCHUP, futureCatchUp))

        val legacyQuery = """{"requesterDeviceId":"receiver","blobIds":[]}"""
        assertTrue(network.sendNow(sender.id, receiver.id, RelayClipboard.KIND_QUERY, legacyQuery))
        val futureQuery = """{"requesterDeviceId":"sender","blobIds":[],"protocol":99}"""
        assertFalse(network.sendNow(receiver.id, sender.id, RelayClipboard.KIND_QUERY, futureQuery))
    }

    @Test
    fun abandonedTransfersExpireAndReleaseBlobProtection() {
        val root = createTempDirectory("transfer-expiry-protection")
        val blobs = BlobStore(root)
        val bytes = payload(2048, seed = 41)
        val sha = blobs.put(bytes, blobs.sha256(bytes)).getOrThrow()
        val state = TransferStateStore(root.resolve("transfer-state.json"))
        state.ensureOutgoing("peer-1", sha, bytes.size.toLong(), chunk)
        blobs.addReferenceProvider { state.protectedBlobIds() }

        assertTrue(sha in state.protectedBlobIds())
        blobs.collect(orphanGraceMs = 0L, now = System.currentTimeMillis())
        assertTrue(blobs.exists(sha), "pending outgoing blob must be protected from collection")

        val expired = state.pruneTransfers(
            now = System.currentTimeMillis() + TransferStateStore.DEFAULT_STALE_TRANSFER_MS + 1
        )
        assertEquals(1, expired)
        assertTrue(state.protectedBlobIds().isEmpty())
        blobs.collect(orphanGraceMs = 0L, now = System.currentTimeMillis())
        assertFalse(blobs.exists(sha), "expired abandoned transfer must release its blob for GC")
        state.close()
    }

    @Test
    fun statePersistenceFailureRollsBackMemoryAndKeepsLastDurableState() {
        val root = createTempDirectory("transfer-state-durability")
        val path = root.resolve("transfer-state.json")
        var fail = false
        val now = 1_000L
        val sha = BlobStore(root).sha256(payload(4096, seed = 43))
        val sha2 = BlobStore(root).sha256(payload(2048, seed = 47))
        val state = TransferStateStore(path, clock = { now }, failWrites = { fail })

        state.ensureOutgoing("peer-1", sha, 4096L, 1024, now = now)
        state.ensureOutgoingItem("peer-1", "item-1", listOf(sha), now = now)
        state.ensureIncoming(sha, 4096L, 1024, now = now)
        state.ensureIncoming(sha2, 2048L, 1024, now = now)

        // markIncomingVerified alone must persist even when no chunk write
        // happened in this process window.
        assertTrue(state.markIncomingVerified(sha, now = now + 1))
        val afterVerify = TransferStateStore(path, clock = { now })
        assertTrue(afterVerify.incoming(sha)?.verified == true, "completion must be flushed")
        afterVerify.close()

        fail = true
        assertNull(state.recordOutgoingConfirmed("peer-1", sha, listOf(ByteRange(0L, 1024L)), now = now + 2))
        assertTrue(state.outgoing("peer-1", sha)!!.confirmedRanges.isEmpty())
        assertFalse(state.markOutgoingVerified("peer-1", sha, now = now + 3))
        assertFalse(state.outgoing("peer-1", sha)!!.verified)
        assertFalse(state.markOutgoingItemVerified("peer-1", "item-1", listOf(sha), now = now + 4))
        assertFalse(state.outgoingItem("peer-1", "item-1")!!.verified)
        assertFalse(state.outgoing("peer-1", sha)!!.verified)
        assertFalse(state.markIncomingVerified(sha2, now = now + 5))
        assertFalse(state.incoming(sha2)!!.verified)

        val onDisk = TransferStateStore(path, clock = { now })
        assertTrue(onDisk.outgoing("peer-1", sha)!!.confirmedRanges.isEmpty())
        assertFalse(onDisk.outgoing("peer-1", sha)!!.verified)
        assertFalse(onDisk.outgoingItem("peer-1", "item-1")!!.verified)
        assertFalse(onDisk.incoming(sha2)!!.verified)
        assertTrue(onDisk.incoming(sha)!!.verified)
        onDisk.close()

        fail = false
        assertNotNull(state.recordOutgoingConfirmed("peer-1", sha, listOf(ByteRange(0L, 1024L)), now = now + 6))
        assertTrue(state.markIncomingVerified(sha2, now = now + 7))
        assertTrue(state.markOutgoingVerified("peer-1", sha, now = now + 8))
        assertTrue(state.markOutgoingItemVerified("peer-1", "item-1", listOf(sha), now = now + 9))
        val finalState = TransferStateStore(path, clock = { now })
        assertEquals(listOf(ByteRange(0L, 4096L)), finalState.outgoing("peer-1", sha)!!.confirmedRanges)
        assertTrue(finalState.outgoing("peer-1", sha)!!.verified)
        assertTrue(finalState.outgoingItem("peer-1", "item-1")!!.verified)
        assertTrue(finalState.incoming(sha2)!!.verified)
        finalState.close()
        state.close()
    }
}
