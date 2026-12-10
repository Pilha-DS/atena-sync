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
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.slf4j.LoggerFactory
import java.lang.management.ManagementFactory
import java.net.InetAddress
import java.nio.file.Files
import java.nio.file.Paths
import java.security.KeyFactory
import java.security.PublicKey
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.util.Base64

/**
 * Commands from the Jarvis server, executed on this PC.
 *
 * The hub relay is the transport (the server cannot open a connection into a
 * home network), and the hub token alone must never be enough to run anything
 * here: that is why every command carries an Ed25519 signature and the public
 * key lives on this machine. A leaked hub token fills the queue; it does not
 * execute.
 *
 * Wire format, deliberately one string so the signature covers the exact bytes:
 *
 *     kind    = "control"
 *     payload = "<base64(signature)>." + <compact JSON>
 *
 * The reply is `kind = "controlres"` with plain JSON. It is not signed in this
 * phase: it only reports what happened, it cannot change anything, and it is
 * bound to the request `id` the caller generated. The dangerous direction is
 * the one that is signed.
 *
 * Clock: a command older than [CLOCK_SKEW_MS] is refused, so a frame that sat
 * in the hub queue cannot be replayed later. Ids are remembered (bounded) for
 * the same reason.
 */
class RelayCommands(
    private val database: Database,
    private val config: Config,
    /**
     * Shows a desktop notification. Injected instead of reaching into
     * [NotificationWatcher] so the executor stays testable without D-Bus.
     */
    private val notify: (title: String, body: String, urgency: Int) -> Boolean,
    /** Best-effort LAN address, reported by `status`. */
    private val localIp: () -> String,
    /** Pushes one frame to `<deviceId>.relay`; false when it did not arrive. */
    private val push: suspend (toDeviceId: String, kind: String, payload: String) -> Boolean
) {
    private val log = LoggerFactory.getLogger(RelayCommands::class.java)
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    /** Loaded once: a missing key is a configuration state, not an error per frame. */
    private val publicKey: PublicKey? = loadPublicKey()

    /** Bounded memory of accepted ids, so a duplicate frame is dropped. */
    private val seenIds = object : LinkedHashSet<String>() {
        override fun add(element: String): Boolean {
            val added = super.add(element)
            if (size > MAX_SEEN_IDS) {
                val oldest = iterator()
                if (oldest.hasNext()) {
                    oldest.next()
                    oldest.remove()
                }
            }
            return added
        }
    }

    /**
     * Handles one frame addressed to this daemon's inbox.
     *
     * Returns true when the frame belonged to this executor — including the
     * rejected cases, so the relay does not keep a frame it will never use.
     */
    suspend fun handle(frame: RelayFrameDto): Boolean {
        if (frame.kind != KIND_CONTROL) return false
        if (!config.commandsEnabled) return true

        val key = publicKey ?: run {
            log.debug("relay command ignored: no public key at {}", config.commandsPubKeyFile)
            return true
        }

        val request = decodeSigned(frame.payload, key) ?: run {
            log.warn("relay command from {} rejected: bad signature", frame.fromDeviceId)
            return true
        }
        if (request.op != OP_CONTROL) return true
        if (request.id.isBlank() || request.replyTo.isBlank()) {
            log.warn("relay command without id/replyTo ignored")
            return true
        }

        val now = System.currentTimeMillis()
        if (request.ts <= 0L || kotlin.math.abs(now - request.ts) > CLOCK_SKEW_MS) {
            log.warn(
                "relay command {} refused: timestamp {} is out of the {} ms window",
                request.id,
                request.ts,
                CLOCK_SKEW_MS
            )
            return true
        }
        if (!seenIds.add(request.id)) {
            log.debug("relay command {} is a replay, ignored", request.id)
            return true
        }

        val response = runCatching { execute(request) }
            .getOrElse { error ->
                log.warn("relay command {} failed: {}", request.id, error.message)
                response(request, ok = false, error = "falha ao executar: ${error.message}")
            }

        val payload = runCatching {
            json.encodeToString(ControlResponse.serializer(), response)
        }.getOrElse { error ->
            log.warn("relay command {}: could not encode the reply: {}", request.id, error.message)
            return true
        }
        if (!push(request.replyTo, KIND_RESULT, payload)) {
            log.warn("relay command {}: reply to {} not delivered", request.id, request.replyTo)
        }
        return true
    }

    // --- Actions ---------------------------------------------------------

    private fun execute(request: ControlRequest): ControlResponse {
        val action = request.action.trim().lowercase()
        return when (action) {
            ACTION_STATUS -> response(request, ok = true, data = statusData())
            ACTION_NOTIFY -> notifyAction(request)
            else -> response(
                request,
                ok = false,
                error = "ação não permitida: '${request.action}' (disponíveis: ${ACTIONS.joinToString()})"
            )
        }
    }

    private fun notifyAction(request: ControlRequest): ControlResponse {
        val title = text(request.args, "title", MAX_TITLE).ifBlank { "Jarvis" }
        val body = text(request.args, "body", MAX_BODY)
        val urgency = urgency(request.args)
        val shown = runCatching { notify(title, body, urgency) }.getOrDefault(false)
        if (!shown) {
            return response(
                request,
                ok = false,
                error = "o PC não conseguiu mostrar a notificação " +
                    "(notify-send/gdbus ausente ou sessão sem D-Bus)"
            )
        }
        return response(request, ok = true, data = buildJsonObject { put("shown", true) })
    }

    /**
     * Facts the server needs to decide anything else: is this the right
     * machine, is it up, is there room. Nothing here is secret.
     */
    private fun statusData(): JsonObject = buildJsonObject {
        put("hostname", hostname())
        put("deviceId", database.deviceId())
        put("deviceName", config.deviceName)
        put("os", System.getProperty("os.name").orEmpty())
        put("osVersion", System.getProperty("os.version").orEmpty())
        put("arch", System.getProperty("os.arch").orEmpty())
        put("user", System.getProperty("user.name").orEmpty())
        put("uptimeSeconds", uptimeSeconds())
        loadAverage1()?.let { put("loadAverage1", it) }
        memory()?.let { (total, free) ->
            put("memoryTotalBytes", total)
            put("memoryFreeBytes", free)
        }
        localIp().trim().takeIf { it.isNotEmpty() }?.let { put("lanIp", it) }
        diskFreeBytes()?.let { put("dataDirFreeBytes", it) }
        put("commandsEnabled", config.commandsEnabled && publicKey != null)
        put("timestamp", System.currentTimeMillis())
    }

    // --- Signature -------------------------------------------------------

    /** Returns the request only when the signature matches the exact JSON bytes. */
    private fun decodeSigned(payload: String, key: PublicKey): ControlRequest? {
        val separator = payload.indexOf('.')
        if (separator <= 0 || separator >= payload.length - 1) return null
        val signature = runCatching {
            Base64.getDecoder().decode(payload.substring(0, separator))
        }.getOrNull() ?: return null
        val jsonText = payload.substring(separator + 1)

        val valid = runCatching {
            val verifier = Signature.getInstance("Ed25519")
            verifier.initVerify(key)
            verifier.update(jsonText.toByteArray(Charsets.UTF_8))
            verifier.verify(signature)
        }.getOrDefault(false)
        if (!valid) return null

        return runCatching {
            json.decodeFromString(ControlRequest.serializer(), jsonText)
        }.getOrNull()
    }

    /**
     * Reads an Ed25519 public key in SubjectPublicKeyInfo PEM — the format
     * `openssl pkey -pubout` and `atena-mcp` write.
     */
    private fun loadPublicKey(): PublicKey? {
        if (!config.commandsEnabled) {
            log.info("relay commands disabled by configuration")
            return null
        }
        val file = config.commandsPubKeyFile
        if (!Files.isRegularFile(file)) {
            log.info("relay commands idle: no public key at {} (copy commands.pub there)", file)
            return null
        }
        return runCatching {
            val body = Files.readString(file)
                .lineSequence()
                .filterNot { it.contains("-----") }
                .joinToString("")
                .filterNot { it.isWhitespace() }
            val der = Base64.getDecoder().decode(body)
            KeyFactory.getInstance("Ed25519").generatePublic(X509EncodedKeySpec(der))
        }.onFailure { error ->
            log.warn("relay commands idle: {} is not an Ed25519 public key: {}", file, error.message)
        }.getOrNull()
    }

    // --- Plumbing --------------------------------------------------------

    private fun response(
        request: ControlRequest,
        ok: Boolean,
        error: String = "",
        data: JsonObject = JsonObject(emptyMap())
    ) = ControlResponse(
        id = request.id,
        action = request.action,
        ok = ok,
        error = error,
        data = data,
        ts = System.currentTimeMillis()
    )

    private fun text(args: JsonObject, key: String, limit: Int): String =
        (args[key])?.jsonPrimitive?.contentOrNull?.trim()?.take(limit).orEmpty()

    private fun urgency(args: JsonObject): Int = when (text(args, "urgency", 12).lowercase()) {
        "low", "0", "baixa" -> 0
        "critical", "2", "critica", "crítica" -> 2
        else -> 1
    }

    private fun hostname(): String = runCatching {
        InetAddress.getLocalHost().hostName
    }.getOrNull()?.takeIf { it.isNotBlank() }
        ?: System.getenv("HOSTNAME").orEmpty().ifBlank { "unknown" }

    private fun uptimeSeconds(): Long = runCatching {
        Files.readString(Paths.get("/proc/uptime")).substringBefore(' ').toDouble().toLong()
    }.getOrNull() ?: (ManagementFactory.getRuntimeMXBean().uptime / 1000L)

    private fun loadAverage1(): Double? {
        val bean = ManagementFactory.getOperatingSystemMXBean() as? com.sun.management.OperatingSystemMXBean
            ?: return null
        return bean.systemLoadAverage.takeIf { it >= 0.0 }
    }

    private fun memory(): Pair<Long, Long>? {
        val bean = ManagementFactory.getOperatingSystemMXBean() as? com.sun.management.OperatingSystemMXBean
            ?: return null
        return runCatching { bean.totalMemorySize to bean.freeMemorySize }.getOrNull()
    }

    private fun diskFreeBytes(): Long? = runCatching {
        Files.getFileStore(config.dataDir).usableSpace
    }.getOrNull()

    /** Request body of a `control` frame, after the signature was checked. */
    @Serializable
    data class ControlRequest(
        val op: String = "",
        val id: String = "",
        val action: String = "",
        val args: JsonObject = JsonObject(emptyMap()),
        val ts: Long = 0L,
        /** Device id whose `<id>.relay` inbox the reply goes to. */
        val replyTo: String = ""
    )

    /** Body of the matching `controlres` frame. */
    @Serializable
    data class ControlResponse(
        val op: String = OP_RESULT,
        val id: String = "",
        val action: String = "",
        val ok: Boolean = false,
        val error: String = "",
        val data: JsonObject = JsonObject(emptyMap()),
        val ts: Long = 0L
    )

    companion object {
        const val KIND_CONTROL = "control"
        const val KIND_RESULT = "controlres"

        const val OP_CONTROL = "control"
        const val OP_RESULT = "controlres"

        /** Phase 0 surface. Anything not listed here is refused with a reason. */
        val ACTIONS = setOf(ACTION_STATUS, ACTION_NOTIFY)

        const val ACTION_STATUS = "status"
        const val ACTION_NOTIFY = "notify"

        /** The hub expires a frame in 300 s; a replay window must be shorter. */
        const val CLOCK_SKEW_MS = 240_000L

        private const val MAX_SEEN_IDS = 256
        private const val MAX_TITLE = 120
        private const val MAX_BODY = 1_000
    }
}
