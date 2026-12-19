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
import com.openappslabs.sync.runtime.ActivationPolicy
import com.openappslabs.sync.runtime.CallbackModule
import com.openappslabs.sync.runtime.DemandSource
import com.openappslabs.sync.runtime.ModuleSupervisor
import io.ktor.server.cio.CIO
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import java.nio.file.Paths
import java.util.concurrent.atomic.AtomicReference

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
    private var supervisor: ModuleSupervisor? = null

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
    fun clipboardSync(): ClipboardSync? {
        supervisor?.wake("clipboard", DemandSource.LOCAL_ACTIVITY)
        return clipboardSync
    }
    fun notifications(): NotificationService? = notificationService
    fun notificationSync(): NotificationSync? {
        supervisor?.wake("notifications", DemandSource.LOCAL_ACTIVITY)
        return notificationSync
    }

    /** Wakes a module on a local demand event (bridge/IME/permission flow). */
    fun demandModule(id: String, source: DemandSource = DemandSource.LOCAL_ACTIVITY) {
        supervisor?.wake(id, source)
    }

    /** Re-evaluates modules after the in-app settings changed the database directly. */
    fun onConfigChanged() {
        supervisor?.signal(DemandSource.CONFIG_CHANGED)
        supervisor?.restart("ap_auto", DemandSource.CONFIG_CHANGED)
    }

    /** Restarts the hub agent after the in-app hub form changed the database. */
    fun onHubConfigChanged() {
        supervisor?.signal(DemandSource.HUB_CONFIG_CHANGED)
        supervisor?.restart("hub", DemandSource.HUB_CONFIG_CHANGED)
    }
    fun blobs(): BlobStore? = blobStore
    fun apManager(): ApManager? = apManager
    fun policy(): TransportPolicy? = transportPolicy

    /** Re-registers the screenshot watcher after the media permission is granted. */
    fun onPermissionsChanged() {
        screenshots?.register()
        supervisor?.restart("screenshots", DemandSource.LOCAL_ACTIVITY)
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
            networkKind = { NetworkDetector.current() },
            modules = supervisor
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
        val remoteInstances = RemoteInstanceClient(db, instances, scope)
        lateinit var supervisor: ModuleSupervisor
        lateinit var autoAp: ApAutoConnect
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
                supervisor.hold("clipboard", "peer:${peer.deviceId}", DemandSource.PEER_AVAILABLE)
                supervisor.hold("notifications", "peer:${peer.deviceId}", DemandSource.PEER_AVAILABLE)
                supervisor.signal(DemandSource.PEER_AVAILABLE)
                supervisor.refresh()
                autoAp.wake()
            }

            override fun onPeerDisconnected(peer: DiscoveredPeer) {
                instances.clearRemote(peer.deviceId)
                supervisor.release("clipboard", "peer:${peer.deviceId}")
                supervisor.release("notifications", "peer:${peer.deviceId}")
                supervisor.signal(DemandSource.PEER_LOST)
                autoAp.wake()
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
        // Remote P2P is only created when the hub module activates: without a
        // configured hub there is no rendezvous client and no remote lane.
        val remoteTransportRef = AtomicReference<AppTransport?>(null)
        val appReplication = AppReplication(
            peers = peerReg,
            store = appStreamStore,
            transports = listOf(
                LanAppTransport(client) { db.authToken() },
                ApAppTransport(client) { db.authToken() },
                DynamicAppTransport("p2p_remote") { remoteTransportRef.get() }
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
        orchestrator = orch
        autoAp = ApAutoConnect(
            context = context,
            database = db,
            policy = policy,
            apManager = apMgr,
            scope = scope,
            ownDeviceId = { db.deviceId() }
        )
        apAuto = autoAp

        var remoteAgentRef: RemotePeerAgent? = null
        var relayClipboardRef: RelayClipboard? = null
        var transportHubRef: HubRendezvousClient? = null
        var nsdRef: NsdDiscovery? = null

        fun hubConfigured(): Boolean =
            !db.hubUrl().isNullOrBlank() && !db.hubToken().isNullOrBlank()

        fun hasPairedPeer(): Boolean {
            val own = db.deviceId()
            return db.pairedDeviceIds().any { it.isNotBlank() && it != own }
        }

        val clipboardModule = CallbackModule(
            id = "clipboard",
            policy = ActivationPolicy.OnDemand(
                enabled = { config.clipboardEnabled }
            ),
            startAction = { sync.start() },
            stopAction = { sync.stop() }
        )
        val notificationsModule = CallbackModule(
            id = "notifications",
            policy = ActivationPolicy.OnDemand(
                enabled = { config.notificationsEnabled }
            ),
            startAction = { notifSync.start() },
            stopAction = { notifSync.stop() }
        )
        val screenshotsModule = CallbackModule(
            id = "screenshots",
            requires = setOf("clipboard"),
            policy = ActivationPolicy.OnConfig { config.clipboardEnabled },
            startAction = {
                if (screenshots == null) {
                    screenshots = ScreenshotWatcher(
                        context = context,
                        clipboard = clipboard,
                        sync = sync,
                        blobs = blobs,
                        maxBytes = config.clipboardMaxBytes,
                        scope = scope
                    )
                }
                screenshots?.register()
            },
            stopAction = {
                runCatching { screenshots?.close() }
                screenshots = null
            }
        )
        val mdnsModule = CallbackModule(
            id = "mdns",
            policy = ActivationPolicy.OnConfig {
                !config.disableMdns && policy.isEnabled(TransportPolicy.ID_LAN)
            },
            startAction = {
                if (nsdRef == null) {
                    val discovery = NsdDiscovery(
                        context = context,
                        deviceId = db.deviceId(),
                        deviceName = config.deviceName,
                        lanPort = config.lanPort,
                        peers = peerReg,
                        connections = conn,
                        onDiscovered = { peer ->
                            presence.remember(peer.deviceId, peer.host, peer.port, peer.deviceName)
                        }
                    )
                    nsdRef = discovery
                    nsd = discovery
                    discovery.start()
                }
            },
            stopAction = {
                runCatching { nsdRef?.close() }
                nsdRef = null
                nsd = null
            }
        )
        val apAutoModule = CallbackModule(
            id = "ap_auto",
            policy = ActivationPolicy.OnConfig {
                db.apAutoConnect() &&
                    policy.apEffectiveRole() != null &&
                    hasPairedPeer()
            },
            startAction = { autoAp.start() },
            stopAction = { autoAp.stop() }
        )
        val hubModule = CallbackModule(
            id = "hub",
            policy = ActivationPolicy.OnConfig { hubConfigured() },
            startAction = {
                val url = db.hubUrl().orEmpty()
                val token = db.hubToken().orEmpty()
                if (url.isNotBlank() && token.isNotBlank()) {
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
                    val relay = RelayClipboard(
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
                    )
                    val transportHub = HubRendezvousClient(
                        baseUrl = url,
                        token = { db.hubToken().orEmpty() },
                        networkGate = networkGate
                    )
                    val remoteTransport = RemotePeerTransport(
                        hub = transportHub,
                        selfDeviceId = db.deviceId(),
                        token = { db.authToken() },
                        endpointOf = { deviceId -> peerReg.get(deviceId)?.baseUrl() }
                    )
                    remoteAgentRef = agent
                    relayClipboardRef = relay
                    transportHubRef = transportHub
                    remoteAgent = agent
                    relayClipboard = relay
                    remoteTransportRef.set(remoteTransport)
                    agent.attachRelay(relay)
                    sync.attachRelay(relay)
                    notifSync.attachRelay(relay)
                    agent.start()
                    relay.start()
                    supervisor.hold("clipboard", "hub", DemandSource.HUB_CONFIG_CHANGED)
                    supervisor.hold("notifications", "hub", DemandSource.HUB_CONFIG_CHANGED)
                }
            },
            stopAction = {
                supervisor.release("clipboard", "hub")
                supervisor.release("notifications", "hub")
                sync.attachRelay(null)
                notifSync.attachRelay(null)
                runCatching { relayClipboardRef?.stop() }
                runCatching { remoteAgentRef?.stop() }
                runCatching {
                    (remoteTransportRef.getAndSet(null) as? RemotePeerTransport)?.close()
                }
                runCatching { transportHubRef?.close() }
                relayClipboardRef = null
                remoteAgentRef = null
                transportHubRef = null
                remoteAgent = null
                relayClipboard = null
            }
        )
        val legacyHubModule = CallbackModule(
            id = "legacy_hub",
            policy = ActivationPolicy.OnConfig { config.legacyHub },
            startAction = {},
            stopAction = {}
        )

        val modules = ModuleSupervisor(
            scope = scope,
            modules = listOf(
                clipboardModule,
                notificationsModule,
                screenshotsModule,
                mdnsModule,
                apAutoModule,
                hubModule,
                legacyHubModule
            )
        )
        supervisor = modules
        this.supervisor = modules
        modules.start()
        orch.start()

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
                onHubChanged = { modules.restart("hub", DemandSource.HUB_CONFIG_CHANGED) },
                syncSecurity = security,
                networkKind = { NetworkDetector.current() },
                modules = modules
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
                onHubChanged = { modules.restart("hub", DemandSource.HUB_CONFIG_CHANGED) },
                syncSecurity = security,
                networkKind = { NetworkDetector.current() },
                modules = modules
            )
        }.also { it.start(wait = false) }

        Log.i(TAG, "Atena Sync listening loopback=${config.loopbackPort} lan=${config.lanPort}")
        return db.authToken()
    }

    override fun close() {
        runBlocking {
            runCatching { supervisor?.shutdown() }
        }
        supervisor = null
        orchestrator?.stop()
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
