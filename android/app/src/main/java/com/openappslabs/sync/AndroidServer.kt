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

import android.content.Context
import android.util.Log
import com.openappslabs.atena.sdk.android.AndroidNetworkFacts
import com.openappslabs.atena.sdk.hub.HubRendezvousClient
import com.openappslabs.atena.sdk.network.NetworkGate
import com.openappslabs.atena.sdk.network.NetworkPolicy
import com.openappslabs.atena.sdk.transport.RemotePeerTransport
import io.ktor.server.cio.CIO
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import java.nio.file.Paths

/** Boots loopback + LAN Ktor CIO engines and NSD discovery on Android. */
class AndroidServer(private val context: Context) : AutoCloseable {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var database: Database? = null
    private var orchestrator: SyncOrchestrator? = null
    private var remote: RemoteSyncClient? = null
    private var peerProbe: PeerProbe? = null
    private var apPeers: ApPeerProbe? = null
    private var apManager: ApManager? = null
    private var apAuto: ApAutoConnect? = null
    private var transportPolicy: TransportPolicy? = null
    private var remoteAgent: RemotePeerAgent? = null
    private var connections: ConnectionManager? = null
    private var nsd: NsdDiscovery? = null
    private var loopback: EmbeddedServer<*, *>? = null
    private var lan: EmbeddedServer<*, *>? = null

    private var peers: PeerRegistry? = null
    private var config: Config? = null
    private var clipboardService: ClipboardService? = null
    private var clipboardSync: ClipboardSync? = null
    private var notificationService: NotificationService? = null
    private var notificationSync: NotificationSync? = null
    private var relayClipboard: RelayClipboard? = null
    private var blobStore: BlobStore? = null
    private var screenshots: ScreenshotWatcher? = null

    private var pairing: PairingService? = null
    private var instances: InstanceRegistry? = null
    private var lanPresence: LanPresence? = null
    private var syncSecurity: SyncSecurity? = null

    val token: String get() = database?.authToken().orEmpty()
    val deviceId: String get() = database?.deviceId().orEmpty()
    fun connections(): ConnectionManager? = connections
    fun database(): Database? = database
    fun orchestrator(): SyncOrchestrator? = orchestrator
    fun pairing(): PairingService? = pairing
    fun instances(): InstanceRegistry? = instances
    fun clipboard(): ClipboardService? = clipboardService
    fun clipboardSync(): ClipboardSync? = clipboardSync
    fun notifications(): NotificationService? = notificationService
    fun notificationSync(): NotificationSync? = notificationSync
    fun blobs(): BlobStore? = blobStore
    fun apManager(): ApManager? = apManager
    fun policy(): TransportPolicy? = transportPolicy

    /** Re-registers the screenshot watcher after the media permission is granted. */
    fun onPermissionsChanged() {
        screenshots?.register()
    }

    fun statusSnapshot(): StatusResponse? {
        val db = database ?: return null
        val orch = orchestrator ?: return null
        val conn = connections ?: return null
        val peerReg = peers ?: return null
        val cfg = config ?: return null
        return buildStatusResponse(
            database = db,
            orchestrator = orch,
            connections = conn,
            peers = peerReg,
            config = cfg,
            networkKind = { NetworkDetector.current() }
        )
    }

    fun start(): String {
        NetworkDetector.bind(context)
        val dataDir = Paths.get(context.filesDir.absolutePath, "atena-sync")
        ensureDir(dataDir)
        val config = Config(
            loopbackPort = DEFAULT_LOOPBACK_PORT,
            lanPort = DEFAULT_LAN_PORT,
            dataDir = dataDir,
            tokenOverride = null,
            hubUrl = null,
            hubToken = null,
            deviceName = android.os.Build.MODEL?.take(40) ?: "Android",
            deviceIdOverride = null,
            disableMdns = false
        )
        val db = Database(config.databaseFile)
        // Prefer the token pasted in MainActivity so the phone matches the PC.
        db.init(PairingPrefs.token(context), null)
        database = db
        this.config = config
        val security = SyncSecurity(db, config.dataDir)
        syncSecurity = security

        val policy = TransportPolicy(platformHostsPc = false)
        policy.loadFromDatabase(db)
        transportPolicy = policy
        val syncService = SyncService(db)
        val agendaSyncService = AgendaSyncService(db)
        val agendaTimersSyncService = AgendaTimersSyncService(db)
        val conn = ConnectionManager(policy)
        connections = conn
        val peerReg = PeerRegistry()
        peers = peerReg
        val events = EventBus()
        val instances = InstanceRegistry(db, events)
        this.instances = instances
        val messaging = MessagingService(db, instances, events, conn, peerReg)
        val pairingService = PairingService(
            database = db,
            peers = peerReg,
            events = events,
            deviceName = config.deviceName,
            lanPort = config.lanPort,
            scope = scope,
            onTokenAdopted = { token -> PairingPrefs.saveToken(context, token) }
        )
        pairing = pairingService
        // Clipboard: the applier writes into the Android clipboard; the sync
        // pulls what the PC copied. Reading the phone clipboard happens in the
        // IME, where Android still permits it.
        val blobs = BlobStore(config.dataDir)
        blobStore = blobs
        val transferState = TransferStateStore(config.dataDir.resolve("transfer-state.json"))
        blobs.addReferenceProvider { transferState.protectedBlobIds() }
        val clipboard = ClipboardService(
            database = db,
            blobs = blobs,
            events = events,
            maxBytes = config.clipboardMaxBytes,
            history = config.clipboardHistory
        )
        clipboardService = clipboard
        val applier = AndroidClipboardApplier(context, blobs)
        val sync = ClipboardSync(
            database = db,
            peers = peerReg,
            clipboard = clipboard,
            blobs = blobs,
            applier = applier,
            config = config,
            scope = scope,
            transferState = transferState
        )
        clipboardSync = sync
        val notifService = NotificationService(
            database = db,
            events = events,
            history = config.notificationsHistory
        )
        notificationService = notifService
        val notifApplier = AndroidNotificationApplier(context)
        val notifSync = NotificationSync(
            database = db,
            peers = peerReg,
            notifications = notifService,
            applier = notifApplier,
            config = config,
            scope = scope
        )
        notificationSync = notifSync
        // Aplica o limite de histórico já no boot, não só na próxima chegada.
        clipboard.trimHistory()
        notifService.trimHistory()
        // Screenshots do not pass through the clipboard; MediaStore is the only
        // place they appear, and only the media permission opens it.
        screenshots = ScreenshotWatcher(
            context = context,
            clipboard = clipboard,
            sync = sync,
            blobs = blobs,
            maxBytes = config.clipboardMaxBytes,
            scope = scope
        ).also { it.register() }
        val remoteInstances = RemoteInstanceClient(db, instances, scope)
        peerReg.listener = object : PeerListener {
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
        val client = RemoteSyncClient()
        remote = client
        // Universal streams (Atena Protocol v1): local replica + peer loop.
        // Independent of the hub, the same as on the desktop daemon.
        val sharedActivity = SyncActivity()
        val networkPolicy = NetworkPolicy(
            allowMobileData = config.allowMobileData,
            allowMetered = config.allowMetered,
            allowUnknown = config.allowUnknown
        )
        val networkGate = NetworkGate(policy = { networkPolicy }, facts = AndroidNetworkFacts(context))
        val appStreamStore = AppStreamStore(db, config.maxSnapshotBytes) { db.deviceId() }
        // Remote P2P is only a candidate when the hub is configured: it is the
        // rendezvous point and the relay of last resort. Same rule as the
        // desktop daemon, so both sides can fall back LAN → AP → internet.
        val hubRendezvous = run {
            val url = db.hubUrl()
            val token = db.hubToken()
            if (url.isNullOrBlank() || token.isNullOrBlank()) null
            else HubRendezvousClient(
                baseUrl = url,
                token = { db.hubToken().orEmpty() },
                networkGate = networkGate
            )
        }
        val remoteTransport = hubRendezvous?.let { hub ->
            RemotePeerTransport(
                hub = hub,
                selfDeviceId = db.deviceId(),
                token = { db.authToken() },
                endpointOf = { deviceId ->
                    peerReg.get(deviceId)?.baseUrl()
                }
            )
        }
        val appReplication = AppReplication(
            peers = peerReg,
            store = appStreamStore,
            transports = listOfNotNull(
                LanAppTransport(client) { db.authToken() },
                ApAppTransport(client) { db.authToken() },
                remoteTransport
            ),
            activity = sharedActivity,
            networkGate = networkGate
        )
        // Universal streams over the hub: the same replica, so a device that is
        // away from the LAN still converges. Configured once here, never in the
        // apps — they only know the local daemon.
        val hubAppReplication = AppReplication(
            peers = { HubAppTransport.peer(db.hubUrl())?.let { listOf(it) } ?: emptyList() },
            store = appStreamStore,
            transports = listOf(
                HubAppTransport(
                    remote = client,
                    hubUrl = { db.hubUrl() },
                    hubToken = { db.hubToken() }
                )
            ),
            activity = sharedActivity,
            networkGate = networkGate
        )
        val peerProbe = PeerProbe(
            deviceId = { db.deviceId() },
            deviceName = { config.deviceName }
        )
        this.peerProbe = peerProbe
        val presence = LanPresence(
            database = db,
            peers = peerReg,
            connections = conn,
            deviceName = config.deviceName,
            lanPort = config.lanPort,
            localHost = { lanIpv4HostAndroid(context) }
        )
        lanPresence = presence
        val apMgr = ApManager(context, config.dataDir)
        this.apManager = apMgr
        val apPeers = ApPeerProbe(
            peers = peerReg,
            connections = conn,
            lanPort = config.lanPort,
            ownDeviceId = { db.deviceId() },
            gateway = { defaultGatewayAndroid(context) },
            role = { apMgr.status().role }
        )
        this.apPeers = apPeers
        val orch = SyncOrchestrator(
            database = db,
            syncService = syncService,
            agendaSyncService = agendaSyncService,
            agendaTimersSyncService = agendaTimersSyncService,
            connections = conn,
            peers = peerReg,
            remote = client,
            deviceName = config.deviceName,
            scope = scope,
            activity = sharedActivity,
            networkKind = { NetworkDetector.current() },
            lanPresence = presence,
            lanPort = config.lanPort,
            localHost = { lanIpv4HostAndroid(context) },
            apPeers = apPeers,
            appReplication = appReplication,
            hubAppReplication = hubAppReplication,
            legacyHub = config.legacyHub
        )
        orch.start()
        orchestrator = orch
        val autoAp = ApAutoConnect(
            context = context,
            database = db,
            policy = policy,
            apManager = apMgr,
            scope = scope,
            ownDeviceId = { db.deviceId() }
        )
        apAuto = autoAp
        autoAp.start()

        // Presence + relay inbox: the daemon's half of remote P2P.
        val agent = RemotePeerAgent(
            database = db,
            peers = peerReg,
            connections = conn,
            remote = client,
            scope = scope,
            deviceName = config.deviceName,
            networkKind = { NetworkDetector.current() },
            identity = {
                RemotePeerAgent.AgentIdentity(
                    lanHost = lanIpv4HostAndroid(context).orEmpty(),
                    lanPort = config.lanPort,
                    apRole = runCatching { apMgr.status().role }.getOrDefault(ApManager.ROLE_NONE)
                )
            }
        )
        remoteAgent = agent
        agent.start()

        // Clipboard and notifications over the relay: the direct lane needs the
        // peer's address to answer, and two devices on different networks have
        // no route to each other. The agent owns the hub client, so the relay
        // is wired after it exists.
        relayClipboard = RelayClipboard(
            database = db,
            peers = peerReg,
            clipboard = clipboard,
            notifications = notifService,
            blobs = blobs,
            clipboardApplier = applier,
            notificationApplier = notifApplier,
            config = config,
            scope = scope,
            hub = { agent.hubClient() },
            metered = { NetworkDetector.current() == NetworkKind.CELLULAR },
            state = transferState
        ).also { relay ->
            agent.attachRelay(relay)
            sync.attachRelay(relay)
            notifSync.attachRelay(relay)
            relay.start()
        }

        nsd = NsdDiscovery(
            context = context,
            deviceId = db.deviceId(),
            deviceName = config.deviceName,
            lanPort = config.lanPort,
            peers = peerReg,
            connections = conn,
            onDiscovered = { peer ->
                presence.remember(peer.deviceId, peer.host, peer.port, peer.deviceName)
            }
        ).also { it.start() }

        loopback = embeddedServer(CIO, port = config.loopbackPort, host = "127.0.0.1") {
            configureSyncApi(
                database = db,
                syncService = syncService,
                orchestrator = orch,
                connections = conn,
                peers = peerReg,
                config = config,
                loopbackOnlySetup = true,
                instances = instances,
                messaging = messaging,
                events = events,
                pairing = pairingService,
                probe = peerProbe,
                apManager = apMgr,
                clipboard = clipboard,
                blobStore = blobs,
                appStore = appStreamStore,
                clipboardApplier = applier,
                onClipboardPublished = { item -> clipboardSync?.publishToPeers(item) },
                notifications = notifService,
                notificationApplier = notifApplier,
                onNotificationPublished = { item -> notificationSync?.publishToPeers(item) },
                onHubChanged = { agent.reload() },
                syncSecurity = security,
                networkKind = { NetworkDetector.current() }
            )
        }.also { it.start(wait = false) }

        lan = embeddedServer(CIO, port = config.lanPort, host = "0.0.0.0") {
            configureSyncApi(
                database = db,
                syncService = syncService,
                orchestrator = orch,
                connections = conn,
                peers = peerReg,
                config = config,
                loopbackOnlySetup = false,
                instances = instances,
                messaging = messaging,
                events = events,
                pairing = pairingService,
                probe = peerProbe,
                apManager = apMgr,
                clipboard = clipboard,
                blobStore = blobs,
                appStore = appStreamStore,
                clipboardApplier = applier,
                onClipboardPublished = { item -> clipboardSync?.publishToPeers(item) },
                notifications = notifService,
                notificationApplier = notifApplier,
                onNotificationPublished = { item -> notificationSync?.publishToPeers(item) },
                onHubChanged = { agent.reload() },
                syncSecurity = security,
                networkKind = { NetworkDetector.current() }
            )
        }.also { it.start(wait = false) }

        clipboardSync?.start()
        if (config.notificationsEnabled) {
            notificationSync?.start()
        }
        Log.i(TAG, "Atena Sync listening loopback=${config.loopbackPort} lan=${config.lanPort}")
        return db.authToken()
    }

    override fun close() {
        screenshots?.close()
        apAuto?.stop()
        orchestrator?.stop()
        remoteAgent?.stop()
        relayClipboard?.stop()
        nsd?.close()
        lanPresence?.close()
        apPeers?.close()
        apManager?.down()
        peerProbe?.close()
        remote?.close()
        scope.cancel()
        runCatching { loopback?.stop(500, 1000) }
        runCatching { lan?.stop(500, 1000) }
    }

    companion object {
        private const val TAG = "AtenaSyncAndroid"
    }
}

/** Prefer Wi‑Fi IPv4 for hub presence / pairing callbacks. */
internal fun lanIpv4HostAndroid(context: Context): String? {
    val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? android.net.ConnectivityManager
        ?: return lanIpv4HostFallback()
    val network = cm.activeNetwork ?: return lanIpv4HostFallback()
    val props = cm.getLinkProperties(network) ?: return lanIpv4HostFallback()
    return props.linkAddresses
        .mapNotNull { it.address }
        .filterIsInstance<java.net.Inet4Address>()
        .firstOrNull { !it.isLoopbackAddress && !it.isLinkLocalAddress }
        ?.hostAddress
        ?: lanIpv4HostFallback()
}

private fun lanIpv4HostFallback(): String? =
    runCatching {
        java.net.NetworkInterface.getNetworkInterfaces()?.toList()
            ?.asSequence()
            ?.filter { it.isUp && !it.isLoopback }
            ?.flatMap { it.inetAddresses.toList().asSequence() }
            ?.filterIsInstance<java.net.Inet4Address>()
            ?.firstOrNull { !it.isLoopbackAddress && !it.isLinkLocalAddress }
            ?.hostAddress
    }.getOrNull()

/**
 * Default IPv4 gateway of the active network. On the PC's private AP the
 * gateway *is* the PC, which is how the phone finds the daemon without mDNS
 * crossing the host's NAT.
 */
internal fun defaultGatewayAndroid(context: Context): String? {
    val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? android.net.ConnectivityManager
        ?: return null
    val network = cm.activeNetwork ?: return null
    val props = cm.getLinkProperties(network) ?: return null
    return props.routes
        .asSequence()
        .filter { it.isDefaultRoute }
        .mapNotNull { it.gateway }
        .filterIsInstance<java.net.Inet4Address>()
        .firstOrNull { !it.isLoopbackAddress }
        ?.hostAddress
}
