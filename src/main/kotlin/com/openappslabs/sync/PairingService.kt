/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Atena Sync
 */

package com.openappslabs.sync

import com.openappslabs.atena.sdk.discovery.httpBaseUrl
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.timeout
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.slf4j.LoggerFactory
import java.util.concurrent.ConcurrentHashMap

@Serializable
data class PairOffer(
    val fromDeviceId: String = "",
    val fromDeviceName: String = "",
    val fromHost: String = "",
    val fromPort: Int = 0,
    /**
     * One-time secret chosen by the requester. The acceptor echoes it back, so
     * a pending acceptance is only released to whoever opened the request —
     * the device id alone is public in mDNS and must not be enough.
     */
    val secret: String = "",
    val at: Long = System.currentTimeMillis()
)

@Serializable
data class PairComplete(
    val fromDeviceId: String = "",
    val fromDeviceName: String = "",
    val token: String = "",
    /** Echo of [PairOffer.secret]; blank only for peers that predate it. */
    val secret: String = ""
)

@Serializable
data class PairDeviceRequest(
    val deviceId: String = ""
)

@Serializable
data class PairStatusResponse(
    val localDeviceId: String = "",
    val localDeviceName: String = "",
    val pairedDeviceIds: List<String> = emptyList(),
    /** Paired devices with name/host when still visible on LAN. */
    val pairedDevices: List<PeerDto> = emptyList(),
    val nearby: List<PeerDto> = emptyList(),
    val inbox: List<PairOffer> = emptyList(),
    val outgoing: List<PairOffer> = emptyList()
)

@Serializable
data class PairActionResponse(
    val ok: Boolean = true,
    val message: String = ""
)

/**
 * Nearby pairing: discover via mDNS, "Linkar" sends an offer, the other side
 * accepts and shares its pairing token so both daemons match.
 *
 * Accept may fail to *push* complete when the requester's firewall blocks
 * inbound LAN (common on desktop). In that case the acceptor publishes the
 * token for pull; the requester polls `/v1/pair/pull`.
 */
class PairingService(
    private val database: Database,
    private val peers: PeerRegistry,
    private val events: EventBus,
    private val deviceName: String,
    private val lanPort: Int,
    private val scope: CoroutineScope,
    private val onTokenAdopted: ((String) -> Unit)? = null,
    private val http: HttpClient = defaultHttp()
) {
    private val log = LoggerFactory.getLogger(PairingService::class.java)
    private val inbox = ConcurrentHashMap<String, PairOffer>()
    private val outgoing = ConcurrentHashMap<String, PairOffer>()
    /** requester deviceId → complete payload waiting to be pulled */
    private val acceptedPending = ConcurrentHashMap<String, PairComplete>()
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    fun status(): PairStatusResponse {
        val paired = database.pairedDeviceIds()
        val nearbyPeers = peers.all()
        val byId = nearbyPeers.associateBy { it.deviceId }
        val pairedDevices = paired.sorted().map { id ->
            val live = byId[id]
            if (live != null) {
                live.toDto(paired = true)
            } else {
                PeerDto(deviceId = id, deviceName = id.take(8), host = "", port = 0, paired = true)
            }
        }
        return PairStatusResponse(
            localDeviceId = database.deviceId(),
            localDeviceName = deviceName,
            pairedDeviceIds = paired.sorted(),
            pairedDevices = pairedDevices,
            nearby = nearbyPeers.map { it.toDto(paired = it.deviceId in paired) },
            inbox = inbox.values.sortedByDescending { it.at },
            outgoing = outgoing.values.sortedByDescending { it.at }
        )
    }

    /** Called by a remote peer: they want to link with us. */
    fun receiveOffer(offer: PairOffer): PairActionResponse {
        val id = offer.fromDeviceId.trim()
        if (id.isEmpty() || id == database.deviceId()) {
            return PairActionResponse(ok = false, message = "invalid offer")
        }
        if (offer.fromHost.isBlank() || offer.fromPort <= 0) {
            return PairActionResponse(ok = false, message = "missing reply address")
        }
        inbox[id] = offer.copy(at = System.currentTimeMillis())
        events.emit("pair.offer", """{"fromDeviceId":"$id","fromDeviceName":"${offer.fromDeviceName}"}""")
        log.info("pairing offer from {} ({})", offer.fromDeviceName, id)
        return PairActionResponse(ok = true, message = "offer stored")
    }

    /** Local user tapped Linkar on a discovered peer. */
    suspend fun requestLink(deviceId: String): PairActionResponse {
        val peer = peers.get(deviceId.trim())
            ?: return PairActionResponse(ok = false, message = "peer not found on LAN")
        if (peer.deviceId == database.deviceId()) {
            return PairActionResponse(ok = false, message = "cannot pair with self")
        }
        val offer = PairOffer(
            fromDeviceId = database.deviceId(),
            fromDeviceName = deviceName,
            fromHost = localIpv4Toward(peer.host).orEmpty(),
            fromPort = lanPort,
            secret = newToken(),
            at = System.currentTimeMillis()
        )
        outgoing[peer.deviceId] = offer
        val sent = withContext(Dispatchers.IO) {
            runCatching {
                val response = http.post("${peer.baseUrl()}/v1/pair/offer") {
                    timeout { requestTimeoutMillis = 5_000 }
                    contentType(ContentType.Application.Json)
                    setBody(offer)
                }
                response.status == HttpStatusCode.OK
            }.getOrElse {
                log.debug("pair request failed: {}", it.message)
                false
            }
        }
        if (!sent) {
            outgoing.remove(peer.deviceId)
            return PairActionResponse(ok = false, message = "falha ao contactar peer")
        }
        events.emit("pair.requested", """{"deviceId":"${peer.deviceId}"}""")
        watchAcceptance(peer)
        return PairActionResponse(ok = true, message = "pedido enviado — aceite no outro aparelho")
    }

    /**
     * Local user accepts an inbox offer. Tries to push our token to the
     * requester; always publishes for pull so firewalls do not block pairing.
     */
    suspend fun accept(deviceId: String): PairActionResponse {
        val id = deviceId.trim()
        val offer = inbox[id]
            ?: return PairActionResponse(ok = false, message = "nenhum pedido deste aparelho")
        val known = peers.get(id)
        val host = known?.host?.takeIf { it.isNotBlank() && !isVirtualLanHost(it) }
            ?: offer.fromHost.takeIf { it.isNotBlank() && !isVirtualLanHost(it) }
            ?: known?.host?.takeIf { it.isNotBlank() }
            ?: offer.fromHost.takeIf { it.isNotBlank() }
            ?: return PairActionResponse(ok = false, message = "peer sumiu da LAN")
        val port = when {
            known != null && known.port > 0 -> known.port
            offer.fromPort > 0 -> offer.fromPort
            else -> return PairActionResponse(ok = false, message = "porta do peer desconhecida")
        }
        val complete = PairComplete(
            fromDeviceId = database.deviceId(),
            fromDeviceName = deviceName,
            token = database.authToken(),
            secret = offer.secret.trim()
        )
        // Publish first so the requester can pull even if push is firewalled.
        // Peers that predate the secret cannot be served this way: without it,
        // anyone watching mDNS could claim the acceptance and steal the token.
        if (complete.secret.length >= MIN_SECRET_LENGTH) {
            acceptedPending[id] = complete
        } else {
            log.warn("pair offer from {} has no secret — pull disabled (update the peer)", id)
        }
        inbox.remove(id)
        database.addPairedDevice(id)
        database.upsertLanEndpoint(id, host, port, offer.fromDeviceName)
        events.emit("pair.accepted", """{"deviceId":"$id"}""")

        val pushed = withContext(Dispatchers.IO) {
            try {
                val response = http.post("${httpBaseUrl(host, port)}/v1/pair/complete") {
                    timeout { requestTimeoutMillis = 4_000 }
                    contentType(ContentType.Application.Json)
                    setBody(complete)
                }
                response.status == HttpStatusCode.OK
            } catch (error: Throwable) {
                log.info("pair push failed (will rely on pull): {}", error.message)
                false
            }
        }
        if (pushed) {
            acceptedPending.remove(id)
            return PairActionResponse(ok = true, message = "aparelhos linkados")
        }
        return PairActionResponse(
            ok = true,
            message = "aceito — o outro aparelho deve concluir em alguns segundos"
        )
    }

    fun reject(deviceId: String): PairActionResponse {
        val removed = inbox.remove(deviceId.trim()) != null
        acceptedPending.remove(deviceId.trim())
        if (removed) events.emit("pair.rejected", """{"deviceId":"${deviceId.trim()}"}""")
        return PairActionResponse(
            ok = removed,
            message = if (removed) "pedido recusado" else "pedido não encontrado"
        )
    }

    /** Remote acceptor completed pairing and shared their token with us. */
    fun receiveComplete(complete: PairComplete): PairActionResponse {
        val id = complete.fromDeviceId.trim()
        if (id.isEmpty() || complete.token.trim().length < 8) {
            return PairActionResponse(ok = false, message = "complete inválido")
        }
        val pending = outgoing[id]
            ?: return PairActionResponse(ok = false, message = "sem pedido pendente para este peer")
        // The push is unauthenticated (anyone on the LAN can post here), so the
        // one-time secret we invented for this offer is what proves the acceptor
        // is answering our request and not replaying someone else's.
        if (!secretMatches(pending.secret, complete.secret)) {
            log.warn("pair complete from {} rejected: secret mismatch", id)
            return PairActionResponse(ok = false, message = "segredo de pareamento inválido")
        }
        outgoing.remove(id)
        applySharedToken(id, complete)
        return PairActionResponse(ok = true, message = "pareado com ${complete.fromDeviceName.ifBlank { id }}")
    }

    /**
     * Requester pulls acceptance published by the peer (firewall-safe).
     *
     * The device id travels in mDNS, so it cannot be the only proof: without the
     * matching secret any LAN host could ask first and walk away with the token.
     */
    fun pullAcceptance(requesterDeviceId: String, secret: String): PairComplete? {
        val id = requesterDeviceId.trim()
        if (id.isEmpty()) return null
        val pending = acceptedPending[id] ?: return null
        if (!secretMatches(pending.secret, secret)) return null
        return acceptedPending.remove(id)
    }

    fun isPaired(deviceId: String): Boolean = deviceId.trim() in database.pairedDeviceIds()

    private fun watchAcceptance(peer: DiscoveredPeer) {
        val peerId = peer.deviceId
        val myId = database.deviceId()
        val secret = outgoing[peerId]?.secret.orEmpty()
        if (secret.length < MIN_SECRET_LENGTH) return
        scope.launch(Dispatchers.IO) {
            repeat(PULL_ATTEMPTS) {
                if (!outgoing.containsKey(peerId)) return@launch
                val live = peers.get(peerId) ?: peer
                val complete = runCatching {
                    val response = http.get(
                        "${live.baseUrl()}/v1/pair/pull?deviceId=$myId&secret=$secret"
                    ) {
                        timeout { requestTimeoutMillis = 4_000 }
                    }
                    if (response.status == HttpStatusCode.OK) {
                        json.decodeFromString(PairComplete.serializer(), response.bodyAsText())
                    } else {
                        null
                    }
                }.getOrNull()
                if (complete != null && complete.token.trim().length >= 8) {
                    if (outgoing.containsKey(peerId)) {
                        receiveComplete(complete)
                    }
                    return@launch
                }
                delay(PULL_INTERVAL_MS)
            }
            if (outgoing.containsKey(peerId)) {
                log.warn("pairing pull timed out waiting for {}", peerId)
            }
        }
    }

    private fun applySharedToken(peerId: String, complete: PairComplete) {
        database.setAuthToken(complete.token)
        database.addPairedDevice(peerId)
        onTokenAdopted?.invoke(complete.token)
        events.emit("pair.completed", """{"deviceId":"$peerId","fromDeviceName":"${complete.fromDeviceName}"}""")
        log.info("paired with {} — adopted shared token", complete.fromDeviceName.ifBlank { peerId })
    }

    /** Constant-time comparison, so a wrong guess cannot be timed out digit by digit. */
    private fun secretMatches(expected: String, provided: String): Boolean {
        val a = expected.trim()
        val b = provided.trim()
        if (a.length < MIN_SECRET_LENGTH || a.length != b.length) return false
        var diff = 0
        for (i in a.indices) diff = diff or (a[i].code xor b[i].code)
        return diff == 0
    }

    /**
     * LAN IPv4 that would be used to talk to [peerHost]. Avoids Docker/libvirt
     * bridge addresses (e.g. 172.24.0.1) that phones cannot reach.
     */
    private fun localIpv4Toward(peerHost: String?): String? {
        if (!peerHost.isNullOrBlank()) {
            runCatching {
                java.net.DatagramSocket().use { socket ->
                    socket.connect(java.net.InetAddress.getByName(peerHost), lanPort.coerceAtLeast(1))
                    val local = socket.localAddress
                    if (local is java.net.Inet4Address &&
                        !local.isAnyLocalAddress &&
                        !local.isLoopbackAddress
                    ) {
                        return local.hostAddress
                    }
                }
            }
        }
        return localIpv4Fallback()
    }

    private fun localIpv4Fallback(): String? =
        runCatching {
            java.net.NetworkInterface.getNetworkInterfaces()?.toList()
                ?.asSequence()
                ?.filter { ni ->
                    ni.isUp && !ni.isLoopback && !VIRTUAL_IFACE.matches(ni.name)
                }
                ?.flatMap { it.inetAddresses.toList().asSequence() }
                ?.filterIsInstance<java.net.Inet4Address>()
                ?.firstOrNull { !it.isLoopbackAddress && !it.isLinkLocalAddress }
                ?.hostAddress
        }.getOrNull()

    companion object {
        private const val PULL_ATTEMPTS = 60
        private const val PULL_INTERVAL_MS = 2_000L

        /** Below this a "secret" is guessing range; 16 hex chars = 64 bits. */
        private const val MIN_SECRET_LENGTH = 16

        private val VIRTUAL_IFACE =
            Regex("""^(docker\d*|br-.+|veth.+|virbr\d*|tun\d*|tap\d*|wg\d*|zt.+)$""", RegexOption.IGNORE_CASE)

        /** Heuristic: docker/libvirt host bridges are usually *.*.0.1 on 172.16/12. */
        private fun isVirtualLanHost(host: String): Boolean {
            val parts = host.split('.')
            if (parts.size != 4) return false
            val a = parts[0].toIntOrNull() ?: return false
            val b = parts[1].toIntOrNull() ?: return false
            val d = parts[3].toIntOrNull() ?: return false
            if (a == 172 && b in 16..31 && d == 1) return true
            if (host == "192.168.122.1") return true
            return false
        }

        private fun defaultHttp(): HttpClient {
            val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
            return HttpClient(CIO) {
                expectSuccess = false
                install(ContentNegotiation) { json(json) }
                install(HttpTimeout) {
                    connectTimeoutMillis = 3_000
                    requestTimeoutMillis = 5_000
                }
            }
        }
    }
}
