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

import com.openappslabs.atena.sdk.discovery.JvmNetworkFacts
import com.openappslabs.atena.sdk.discovery.httpBaseUrl
import com.openappslabs.atena.sdk.hub.HubRendezvousClient
import com.openappslabs.atena.sdk.network.NetworkPolicy
import com.openappslabs.atena.sdk.selection.SelectorSnapshot
import com.openappslabs.atena.sdk.selection.TransportSelector
import com.openappslabs.atena.sdk.selection.TransportWeights
import com.openappslabs.atena.sdk.transport.RemotePeerTransport
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.slf4j.LoggerFactory
import kotlin.concurrent.thread

fun main(args: Array<String>) {
    // Read by packaging (PKGBUILD check) and by `atena-sync --version`.
    if (args.any { it == "--version" || it == "-V" }) {
        println("${BuildInfo.NAME} ${BuildInfo.VERSION}")
        return
    }
    if (args.firstOrNull()?.equals("ap", ignoreCase = true) == true) {
        runApCommand(args.drop(1))
        return
    }
    val log = LoggerFactory.getLogger("AtenaSync")
    val config = Config.fromEnv()
    ensureDir(config.dataDir)

    val database = Database(config.databaseFile)
    database.init(config.tokenOverride, config.deviceIdOverride)

    if (!config.hubUrl.isNullOrBlank() && !config.hubToken.isNullOrBlank()) {
        database.setHub(config.hubUrl, config.hubToken)
    }

    val policy = TransportPolicy()
    policy.loadFromDatabase(database)
    policy.setWeights(TransportWeights.fromJson(database.transportWeights()))
    if (!config.transportsCsv.isNullOrBlank()) {
        policy.loadFromCsv(config.transportsCsv)
        policy.persist(database)
    }

    // The selector keeps its hysteresis/dwell state across restarts, so a
    // daemon restart does not immediately re-shuffle every peer's lane.
    val selector = TransportSelector(weights = { policy.weights() })
    selector.restore(SelectorSnapshot.fromJson(database.transportSelection()))

    val syncService = SyncService(database)
    val agendaSyncService = AgendaSyncService(database)
    val agendaTimersSyncService = AgendaTimersSyncService(database)
    val connections = ConnectionManager(policy, { policy.weights() }, selector)
    connections.onSwitch = {
        runCatching { database.setTransportSelection(selector.snapshot().toJson()) }
    }
    val peers = PeerRegistry()
    val events = EventBus()
    val instances = InstanceRegistry(database, events)
    val messaging = MessagingService(database, instances, events, connections, peers)
    val remote = RemoteSyncClient()
    val peerProbe = PeerProbe(
        deviceId = { database.deviceId() },
        deviceName = { config.deviceName }
    )
    val apManager = ApManager(config.dataDir)
    val apPeers = ApPeerProbe(
        peers = peers,
        connections = connections,
        lanPort = config.lanPort,
        ownDeviceId = { database.deviceId() },
        gateway = { defaultGatewayIpv4() },
        leaseFile = runCatching { apManager.leaseFile }.getOrNull(),
        role = { apManager.status().role }
    )
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    // Universal streams (Atena Protocol v1): the local replica and the peer
    // loop. This path never touches the hub — it is the zero-cost lane.
    val activity = SyncActivity()
    val appStreamStore = AppStreamStore(database, config.maxSnapshotBytes) { database.deviceId() }
    // Remote P2P is only a candidate when the hub is configured: it is the
    // rendezvous point and the relay of last resort.
    val hubRendezvous = run {
        val url = database.hubUrl()
        val token = database.hubToken()
        if (url.isNullOrBlank() || token.isNullOrBlank()) null
        else HubRendezvousClient(baseUrl = url, token = { database.hubToken().orEmpty() })
    }
    val remoteTransport = hubRendezvous?.let { hub ->
        RemotePeerTransport(
            hub = hub,
            selfDeviceId = database.deviceId(),
            token = { database.authToken() },
            endpointOf = { deviceId ->
                peers.get(deviceId)?.baseUrl()
            }
        )
    }
    val networkPolicy = com.openappslabs.atena.sdk.network.NetworkPolicy(
        allowMobileData = config.allowMobileData,
        allowMetered = config.allowMetered,
        allowUnknown = config.allowUnknownNetwork
    )
    val facts = JvmNetworkFacts()
    val replicationNetworkGate = com.openappslabs.atena.sdk.network.NetworkGate(
        policy = { networkPolicy },
        facts = facts
    )
    val appReplication = AppReplication(
        peers = peers,
        store = appStreamStore,
        transports = listOfNotNull(
            LanAppTransport(remote) { database.authToken() },
            ApAppTransport(remote) { database.authToken() },
            remoteTransport
        ),
        activity = activity,
        networkGate = replicationNetworkGate
    )
    // Universal streams over the hub: the daemon keeps the same replica on the
    // server so a device that is away from the LAN still converges. The apps
    // stay on SERVICE and never see a hub URL or token.
    val hubAppReplication = AppReplication(
        peers = { HubAppTransport.peer(database.hubUrl())?.let { listOf(it) } ?: emptyList() },
        store = appStreamStore,
        transports = listOf(
            HubAppTransport(
                remote = remote,
                hubUrl = { database.hubUrl() },
                hubToken = { database.hubToken() }
            )
        ),
        activity = activity,
        networkGate = replicationNetworkGate
    )
    // Clipboard: local table + content-addressed blobs; the watcher mirrors
    // the desktop clipboard and the sync moves entries to/from peers.
    val blobStore = BlobStore(config.dataDir)
    val syncSecurity = SyncSecurity(database, config.dataDir)
    val transferState = TransferStateStore(config.dataDir.resolve("transfer-state.json"))
    blobStore.addReferenceProvider { transferState.protectedBlobIds() }
    val clipboardService = ClipboardService(
        database = database,
        blobs = blobStore,
        events = events,
        maxBytes = config.clipboardMaxBytes,
        history = config.clipboardHistory
    )
    lateinit var clipboardSync: ClipboardSync
    val clipboardWatcher = ClipboardWatcher(
        dataDir = config.dataDir,
        clipboard = clipboardService,
        blobs = blobStore,
        config = config,
        scope = scope,
        onLocalItem = { item -> clipboardSync.publishToPeers(item) }
    )
    clipboardSync = ClipboardSync(
        database = database,
        peers = peers,
        clipboard = clipboardService,
        blobs = blobStore,
        applier = clipboardWatcher,
        config = config,
        scope = scope,
        transferState = transferState
    )
    lateinit var notificationSync: NotificationSync
    val notificationService = NotificationService(
        database = database,
        events = events,
        history = config.notificationsHistory
    )
    val notificationWatcher = NotificationWatcher(
        notifications = notificationService,
        config = config,
        scope = scope,
        deviceName = config.deviceName,
        onLocalItem = { item -> notificationSync.publishToPeers(item) }
    )
    notificationSync = NotificationSync(
        database = database,
        peers = peers,
        notifications = notificationService,
        applier = notificationWatcher,
        config = config,
        scope = scope
    )
    val pairing = PairingService(
        database = database,
        peers = peers,
        events = events,
        deviceName = config.deviceName,
        lanPort = config.lanPort,
        scope = scope
    )
    val remoteInstances = RemoteInstanceClient(database, instances, scope)
    peers.listener = object : PeerListener {
        override fun onPeerConnected(peer: DiscoveredPeer) {
            events.emitDevice(
                BusEventTypes.DEVICE_CONNECTED,
                DeviceDto(
                    deviceId = peer.deviceId,
                    deviceName = peer.deviceName,
                    host = peer.host,
                    port = peer.port,
                    lastSeenAt = peer.lastSeenAt,
                    local = false
                )
            )
            remoteInstances.refreshAsync(peer)
        }

        override fun onPeerDisconnected(peer: DiscoveredPeer) {
            instances.clearRemote(peer.deviceId)
            events.emitDevice(
                BusEventTypes.DEVICE_DISCONNECTED,
                DeviceDto(
                    deviceId = peer.deviceId,
                    deviceName = peer.deviceName,
                    host = peer.host,
                    port = peer.port,
                    lastSeenAt = peer.lastSeenAt,
                    local = false
                )
            )
        }
    }
    val lanPresence = LanPresence(
        database = database,
        peers = peers,
        connections = connections,
        deviceName = config.deviceName,
        lanPort = config.lanPort,
        localHost = { lanIpv4Host() }
    )
    // Metered guard + heavy outbox: both are driven by the interface the lane
    // really uses, never by "mobile data is on".
    val gate = SyncGate(
        network = facts,
        weights = { policy.weights() },
        policy = { networkPolicy }
    )
    val heavyQueue = HeavyTransferQueue(
        database = database,
        gate = gate,
        remote = remote,
        token = { database.authToken() },
        peers = peers
    )
    val orchestrator = SyncOrchestrator(
        database = database,
        syncService = syncService,
        agendaSyncService = agendaSyncService,
        agendaTimersSyncService = agendaTimersSyncService,
        connections = connections,
        peers = peers,
        remote = remote,
        deviceName = config.deviceName,
        scope = scope,
        activity = activity,
        lanPresence = lanPresence,
        lanPort = config.lanPort,
        localHost = { lanIpv4Host() },
        apPeers = apPeers,
        appReplication = appReplication,
        hubAppReplication = hubAppReplication,
        gate = gate,
        heavyQueue = heavyQueue,
        legacyHub = config.legacyHub
    )
    // The legacy relay replica is not read by the stream path, so a row that
    // only lives there must enter the stream before the peers converge.
    LegacyAgendaImport(database, appStreamStore).runOnce()
    orchestrator.start()
    val apAuto = ApAutoConnect(
        database = database,
        policy = policy,
        apManager = apManager,
        peers = peers,
        remote = remote,
        scope = scope,
        ownDeviceId = { database.deviceId() }
    )
    apAuto.start()

    // Presence + relay inbox: the daemon's half of remote P2P.
    val remoteAgent = RemotePeerAgent(
        database = database,
        peers = peers,
        connections = connections,
        remote = remote,
        gate = gate,
        scope = scope,
        deviceName = config.deviceName,
        identity = {
            RemotePeerAgent.AgentIdentity(
                lanHost = lanIpv4Host().orEmpty(),
                lanPort = config.lanPort,
                apRole = runCatching { apManager.status().role }.getOrDefault(ApManager.ROLE_NONE)
            )
        },
        inboxPollMs = config.inboxPollMs,
        inboxWebSocket = config.inboxWebSocket
    )
    remoteAgent.start()

    // Clipboard and notifications over the relay: the direct lane needs the
    // peer's address to answer, and two devices on different networks have no
    // route to each other. The agent owns the hub client, so the relay is
    // wired after it exists.
    val relayClipboard = RelayClipboard(
        database = database,
        peers = peers,
        clipboard = clipboardService,
        notifications = notificationService,
        blobs = blobStore,
        clipboardApplier = clipboardWatcher,
        notificationApplier = notificationWatcher,
        config = config,
        scope = scope,
        hub = { remoteAgent.hubClient() },
        metered = { gate.facts().let { it.cellular || it.metered } },
        state = transferState
    )
    remoteAgent.attachRelay(relayClipboard)
    clipboardSync.attachRelay(relayClipboard)
    notificationSync.attachRelay(relayClipboard)
    relayClipboard.start()

    val mdns = if (config.disableMdns) {
        null
    } else {
        MdnsDiscovery(
            deviceId = database.deviceId(),
            deviceName = config.deviceName,
            lanPort = config.lanPort,
            peers = peers,
            connections = connections,
            onDiscovered = { peer ->
                lanPresence.remember(peer.deviceId, peer.host, peer.port, peer.deviceName)
            }
        ).also { it.start() }
    }

    val loopback = embeddedServer(Netty, port = config.loopbackPort, host = "127.0.0.1") {
        configureSyncApi(
            database = database,
            syncService = syncService,
            orchestrator = orchestrator,
            connections = connections,
            peers = peers,
            config = config,
            loopbackOnlySetup = true,
            instances = instances,
            messaging = messaging,
            events = events,
            pairing = pairing,
            probe = peerProbe,
            apManager = apManager,
            clipboard = clipboardService,
            blobStore = blobStore,
            appStore = appStreamStore,
            clipboardApplier = clipboardWatcher,
            onClipboardPublished = { item -> clipboardSync.publishToPeers(item) },
            notifications = notificationService,
            notificationApplier = notificationWatcher,
            onNotificationPublished = { item -> notificationSync.publishToPeers(item) },
            gate = gate,
            heavyQueue = heavyQueue,
            onHubChanged = { remoteAgent.reload() },
            syncSecurity = syncSecurity
        )
    }

    val lan = embeddedServer(Netty, port = config.lanPort, host = "0.0.0.0") {
        configureSyncApi(
            database = database,
            syncService = syncService,
            orchestrator = orchestrator,
            connections = connections,
            peers = peers,
            config = config,
            loopbackOnlySetup = false,
            instances = instances,
            messaging = messaging,
            events = events,
            pairing = pairing,
            probe = peerProbe,
            apManager = apManager,
            clipboard = clipboardService,
            blobStore = blobStore,
            appStore = appStreamStore,
            clipboardApplier = clipboardWatcher,
            onClipboardPublished = { item -> clipboardSync.publishToPeers(item) },
            notifications = notificationService,
            notificationApplier = notificationWatcher,
            onNotificationPublished = { item -> notificationSync.publishToPeers(item) },
            gate = gate,
            heavyQueue = heavyQueue,
            syncSecurity = syncSecurity
        )
    }

    Runtime.getRuntime().addShutdownHook(thread(start = false) {
        log.info("shutting down")
        apAuto.stop()
        orchestrator.stop()
        remoteAgent.stop()
        relayClipboard.stop()
        clipboardWatcher.stop()
        notificationWatcher.stop()
        mdns?.close()
        lanPresence.close()
        apPeers.close()
        peerProbe.close()
        remote.close()
        scope.cancel()
        runCatching { loopback.stop(1_000, 2_000) }
        runCatching { lan.stop(1_000, 2_000) }
    })

    loopback.start(wait = false)
    lan.start(wait = false)

    if (config.clipboardEnabled) {
        // Aplica o limite de histórico já no boot; depois disso o GC de blobs
        // pode apagar os payloads que ficaram sem referência.
        clipboardService.trimHistory()
        blobStore.collect(
            referenced = clipboardService.referencedBlobIds() + appStreamStore.referencedBlobHashes()
        )
        clipboardWatcher.start()
        clipboardSync.start()
    }
    if (config.notificationsEnabled) {
        notificationService.trimHistory()
        notificationWatcher.start()
        notificationSync.start()
    }

    log.info(
        """
        |
        |================================================================
        | ${BuildInfo.NAME} ${BuildInfo.VERSION}
        | loopback: http://127.0.0.1:${config.loopbackPort}
        | lan:      0.0.0.0:${config.lanPort}
        | data:     ${config.databaseFile}
        | device:   ${config.deviceName} (${database.deviceId()})
        | hub:      ${database.hubUrl() ?: "(none)"}
        | transports: ${policy.snapshot().filterValues { it }.keys.joinToString(",")}
        |
        | pairing token (share with peers; treat like a password):
        |   ${database.authToken()}
        |
        | status:   http://127.0.0.1:${config.loopbackPort}/
        | apps: point Sync URL at http://127.0.0.1:${config.loopbackPort}
        |       or GET /v1/setup on loopback for token + URL
        | app streams: /v1/apps and /api/v1/apps (Atena Protocol v1)
        | legacy hub bridge: ${if (config.legacyHub) "on" else "off"}
        |================================================================
        """.trimMargin()
    )

    Thread.currentThread().join()
}

/**
 * `atena-sync ap up|down|status|show [--peer <deviceId>] [--channel N]`
 *
 * Derives the AP SSID/PSK from the pairing token, brings up a concurrent AP
 * on the current radio and routes/NATs traffic through the station.
 */
private fun runApCommand(args: List<String>) {
    val config = Config.fromEnv()
    ensureDir(config.dataDir)
    val database = Database(config.databaseFile)
    database.init(config.tokenOverride, config.deviceIdOverride)
    val manager = ApManager(config.dataDir)
    val sub = args.firstOrNull()?.lowercase() ?: "status"

    fun creds(peerId: String): ApCredentials =
        ApIdentity.derive(database.authToken(), database.deviceId(), peerId)

    when (sub) {
        "up" -> {
            val peerId = option(args, "--peer").orEmpty()
            val channel = option(args, "--channel")?.toIntOrNull()
            val resolved = creds(peerId)
            val status = manager.up(resolved, channel)
            if (!status.active) {
                System.err.println("AP não subiu: ${status.reason}")
                kotlin.system.exitProcess(1)
            }
            println("AP ativo")
            println("  ssid    : ${resolved.ssid}")
            println("  psk     : ${resolved.psk}  (WPA3/SAE, derivado do token)")
            println("  canal   : ${status.channel}")
            println("  gateway : ${status.host}")
            println("  oculto  : ${resolved.hidden}")
            if (peerId.isBlank()) {
                println("  dica    : use --peer <deviceId> para gerar o SSID do par")
            }
        }
        "down" -> {
            val status = manager.down()
            println(if (status.active) "AP ainda ativo" else "AP parado")
        }
        "show" -> {
            val resolved = creds(option(args, "--peer").orEmpty())
            println("ssid=${resolved.ssid}")
            println("psk=${resolved.psk}")
            println("hidden=${resolved.hidden}")
        }
        "status" -> {
            val status = manager.status()
            println(
                "implemented=${status.implemented} active=${status.active} " +
                    "ssid=${status.ssid} canal=${status.channel} host=${status.host} ${status.reason}"
            )
        }
        else -> {
            println("uso: atena-sync ap <up|down|status|show> [--peer <deviceId>] [--channel N]")
            kotlin.system.exitProcess(2)
        }
    }
}

private fun option(args: List<String>, name: String): String? {
    val index = args.indexOf(name)
    return if (index >= 0) args.getOrNull(index + 1) else null
}

/**
 * Default IPv4 gateway, used to find the host of a private AP: when this
 * machine is a *client* of the PC's AP, the gateway is the PC itself.
 */
internal fun defaultGatewayIpv4(): String? =
    runCatching {
        val process = ProcessBuilder("ip", "route", "show", "default").start()
        val out = process.inputStream.bufferedReader().readText()
        process.waitFor(2, java.util.concurrent.TimeUnit.SECONDS)
        Regex("""default\s+via\s+(\d+\.\d+\.\d+\.\d+)""")
            .find(out)
            ?.groupValues?.getOrNull(1)
    }.getOrNull()

/** Prefer real Wi‑Fi/Ethernet IPv4; skip docker/libvirt bridges and loopback. */
internal fun lanIpv4Host(): String? =
    runCatching {
        val virtual = Regex(
            """^(docker\d*|br-.+|veth.+|virbr\d*|tun\d*|tap\d*|wg\d*|zt.+|atena-ap)$""",
            RegexOption.IGNORE_CASE
        )
        java.net.NetworkInterface.getNetworkInterfaces()?.toList()
            ?.asSequence()
            ?.filter { ni -> ni.isUp && !ni.isLoopback && !virtual.matches(ni.name) }
            ?.flatMap { it.inetAddresses.toList().asSequence() }
            ?.filterIsInstance<java.net.Inet4Address>()
            ?.firstOrNull { !it.isLoopbackAddress && !it.isLinkLocalAddress }
            ?.hostAddress
    }.getOrNull()
