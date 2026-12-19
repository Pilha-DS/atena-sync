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

import io.ktor.utils.io.jvm.javaio.toInputStream
import com.openappslabs.sync.runtime.DemandSource
import com.openappslabs.sync.runtime.ModuleSupervisor
import com.openappslabs.sync.runtime.ModulesResponse
import com.openappslabs.atena.sdk.selection.TransportMethod
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.install
import io.ktor.server.plugins.calllogging.CallLogging
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.request.header
import io.ktor.server.request.receive
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.respond
import io.ktor.server.response.respondFile
import io.ktor.server.response.respondText
import io.ktor.utils.io.toByteArray
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.routing
import kotlinx.serialization.json.Json

fun Application.configureSyncApi(
    database: Database,
    @Suppress("UNUSED_PARAMETER") syncService: SyncService,
    orchestrator: SyncOrchestrator,
    connections: ConnectionManager,
    peers: PeerRegistry,
    config: Config,
    loopbackOnlySetup: Boolean,
    instances: InstanceRegistry,
    messaging: MessagingService,
    events: EventBus,
    pairing: PairingService,
    probe: PeerProbe? = null,
    apManager: ApManager? = null,
    clipboard: ClipboardService? = null,
    blobStore: BlobStore? = null,
    appStore: AppStreamStore? = null,
    clipboardApplier: ClipboardApplier? = null,
    onClipboardPublished: ((ClipboardItemDto) -> Unit)? = null,
    notifications: NotificationService? = null,
    notificationApplier: NotificationApplier? = null,
    onNotificationPublished: ((NotificationItemDto) -> Unit)? = null,
    gate: SyncGate? = null,
    heavyQueue: HeavyTransferQueue? = null,
    /** Called after the hub URL/token changes, so remote presence restarts. */
    onHubChanged: (() -> Unit)? = null,
    syncSecurity: SyncSecurity? = null,
    networkKind: () -> NetworkKind = { NetworkDetector.current() },
    modules: ModuleSupervisor? = null
) {
    suspend fun demand(id: String, source: DemandSource = DemandSource.REQUEST) {
        modules?.touch(id, source)
    }

    val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = true
    }

    install(ContentNegotiation) { json(json) }
    install(CallLogging)
    install(StatusPages) {
        exception<Throwable> { call, cause ->
            call.application.environment.log.error("request failed", cause)
            call.respond(HttpStatusCode.InternalServerError, ErrorResponse(cause.message ?: "error"))
        }
    }

    /**
     * Best evidence per lane across every destination. The status page shows
     * every Sync-owned method even when a device is not a candidate:
     * "not_eligible" with a reason is more useful than hiding the row. The
     * SDK's embedded P2P methods belong to the apps, not to this daemon.
     */
    fun methodDtos(): List<TransportMethodDto> {
        val best = connections.plans()
            .flatMap { it.candidates }
            .groupBy { it.method }
            .mapValues { (_, choices) -> choices.firstOrNull { it.eligible } ?: choices.first() }
        return TransportMethod.entries.filterNot { it.isPeerToPeer }.map { method ->
            val choice = best[method.id]
            TransportMethodDto(
                method = method.id,
                enabled = connections.policy().isEnabled(method),
                eligible = choice?.eligible == true && !choice.inCooldown,
                score = choice?.score,
                reason = choice?.blockers?.firstOrNull()
                    ?: if (choice?.eligible == true) "ok" else "not_eligible",
                implemented = method != TransportMethod.WIFI_DIRECT &&
                    method != TransportMethod.BLUETOOTH,
                medium = method.medium.id,
                role = method.role.id,
                mediumLabel = method.medium.label,
                roleLabel = method.role.label,
                label = method.displayLabel
            )
        }
    }

    routing {
        get("/health") {
            call.respond(
                HealthResponse(
                    loopbackPort = config.loopbackPort,
                    lanPort = config.lanPort,
                    deviceId = database.deviceId(),
                    deviceName = config.deviceName,
                    peers = peers.all().size,
                    hubConfigured = !database.hubUrl().isNullOrBlank() && !database.hubToken().isNullOrBlank()
                )
            )
        }

        get("/") {
            if (call.request.local.remoteHost !in LOOPBACK_HOSTS) {
                call.respond(HttpStatusCode.Forbidden, ErrorResponse("status page only on loopback"))
                return@get
            }
            val status = buildStatusResponse(
                database, orchestrator, connections, peers, config, networkKind, modules
            )
            call.respondText(StatusPage.render(status), ContentType.Text.Html)
        }

        // Atena Protocol v1: universal app streams. Registered on both paths so
        // a client written for the hub (`/api/v1/apps`) and one written for the
        // daemon (`/v1/apps`) work against either without changes.
        val store = appStore
        val universalBlobs = blobStore
        if (store != null && universalBlobs != null) {
            appStreamsRoutes("/v1/apps", database, store, universalBlobs, config, clipboard, orchestrator.activity(), orchestrator::requestStreamConverge)
            appStreamsRoutes("/api/v1/apps", database, store, universalBlobs, config, clipboard, orchestrator.activity(), orchestrator::requestStreamConverge)
        }
        if (syncSecurity != null) {
            syncSecurityRoutes("/v1/security", database, syncSecurity)
            syncSecurityRoutes("/api/v1/security", database, syncSecurity)
        }

        // "Sync now" of an app on this machine: run one streams round on the
        // spot, hub pass included, instead of waiting for the daemon's tick.
        // The daemon replicates on its own; without this the button only moves
        // data between the app and the daemon.
        post("/v1/streams/refresh") {
            if (!authorize(call, database)) return@post
            val changed = orchestrator.convergeStreamsNow()
            call.respond(StreamsRefreshResponse(changed = changed))
        }

        get("/v1/status") {
            val onLoopback = call.request.local.remoteHost in LOOPBACK_HOSTS
            if (!onLoopback && !authorize(call, database)) return@get
            call.respond(
                buildStatusResponse(
                    database, orchestrator, connections, peers, config, networkKind, modules
                )
            )
        }

        get("/v1/modules") {
            val onLoopback = call.request.local.remoteHost in LOOPBACK_HOSTS
            if (!onLoopback && !authorize(call, database)) return@get
            val supervisor = modules
            call.respond(
                ModulesResponse(modules = supervisor?.statuses() ?: emptyList())
            )
        }

        get("/v1/setup") {
            if (loopbackOnlySetup && call.request.local.remoteHost !in LOOPBACK_HOSTS) {
                call.respond(HttpStatusCode.Forbidden, ErrorResponse("setup only on loopback"))
                return@get
            }
            call.respond(
                SetupResponse(
                    token = database.authToken(),
                    loopbackUrl = "http://127.0.0.1:${config.loopbackPort}",
                    deviceId = database.deviceId(),
                    deviceName = config.deviceName
                )
            )
        }

        put("/v1/token") {
            if (call.request.local.remoteHost !in LOOPBACK_HOSTS) {
                call.respond(HttpStatusCode.Forbidden, ErrorResponse("token write only on loopback"))
                return@put
            }
            val body = call.receive<TokenUpdateRequest>()
            val cleaned = body.token.trim()
            if (cleaned.length < 8) {
                call.respond(
                    HttpStatusCode.BadRequest,
                    TokenUpdateResponse(ok = false, message = "token too short")
                )
                return@put
            }
            database.setAuthToken(cleaned)
            call.respond(TokenUpdateResponse(ok = true, message = "token updated"))
        }

        get("/v1/sync-history") {
            val onLoopback = call.request.local.remoteHost in LOOPBACK_HOSTS
            if (!onLoopback && !authorize(call, database)) return@get
            val limit = call.request.queryParameters["limit"]?.toIntOrNull() ?: 200
            call.respond(
                SyncHistoryResponse(
                    samples = orchestrator.activity().history(limit).map {
                        SyncHistorySampleDto(
                            t = it.t,
                            stream = it.stream,
                            ok = it.ok,
                            via = it.via,
                            target = it.target,
                            pushed = it.pushed,
                            pulled = it.pulled
                        )
                    }
                )
            )
        }

        get("/v1/links") {
            if (!authorize(call, database)) return@get
            val links = connections.all().map { it.toDto() }
            call.respond(
                LinksResponse(
                    links = links,
                    preferred = connections.preferredId(SyncOperation.JOTTER_TEXT)
                )
            )
        }

        get("/v1/peers") {
            if (!authorize(call, database)) return@get
            val paired = database.pairedDeviceIds()
            call.respond(
                PeersResponse(peers = peers.all().map { it.toDto(paired = it.deviceId in paired) })
            )
        }

        // Nearby pairing (offer/complete are LAN-open; accept/request stay loopback).
        get("/v1/pair/status") {
            if (call.request.local.remoteHost !in LOOPBACK_HOSTS) {
                call.respond(HttpStatusCode.Forbidden, ErrorResponse("pair status only on loopback"))
                return@get
            }
            call.respond(pairing.status())
        }

        post("/v1/pair/offer") {
            val body = call.receive<PairOffer>()
            call.respond(pairing.receiveOffer(body))
        }

        post("/v1/pair/complete") {
            val body = call.receive<PairComplete>()
            val response = pairing.receiveComplete(body)
            modules?.refresh()
            call.respond(response)
        }

        // Firewall-safe: requester pulls acceptance published by the peer.
        // The secret is mandatory; `deviceId` alone is public in mDNS.
        get("/v1/pair/pull") {
            val deviceId = call.request.queryParameters["deviceId"].orEmpty()
            val secret = call.request.queryParameters["secret"].orEmpty()
            if (secret.isBlank()) {
                call.respond(HttpStatusCode.BadRequest, ErrorResponse("pairing secret required"))
                return@get
            }
            val complete = pairing.pullAcceptance(deviceId, secret)
            if (complete == null) {
                call.respond(HttpStatusCode.NoContent)
            } else {
                modules?.refresh()
                call.respond(complete)
            }
        }

        post("/v1/pair/request") {
            if (call.request.local.remoteHost !in LOOPBACK_HOSTS) {
                call.respond(HttpStatusCode.Forbidden, ErrorResponse("pair request only on loopback"))
                return@post
            }
            val body = call.receive<PairDeviceRequest>()
            call.respond(pairing.requestLink(body.deviceId))
        }

        post("/v1/pair/accept") {
            if (call.request.local.remoteHost !in LOOPBACK_HOSTS) {
                call.respond(HttpStatusCode.Forbidden, ErrorResponse("pair accept only on loopback"))
                return@post
            }
            val body = call.receive<PairDeviceRequest>()
            val response = pairing.accept(body.deviceId)
            modules?.refresh()
            call.respond(response)
        }

        post("/v1/pair/reject") {
            if (call.request.local.remoteHost !in LOOPBACK_HOSTS) {
                call.respond(HttpStatusCode.Forbidden, ErrorResponse("pair reject only on loopback"))
                return@post
            }
            val body = call.receive<PairDeviceRequest>()
            call.respond(pairing.reject(body.deviceId))
        }

        get("/v1/transports") {
            if (!authorize(call, database)) return@get
            val network = networkKind()
            val hubConfigured = !database.hubUrl().isNullOrBlank() && !database.hubToken().isNullOrBlank()
            call.respond(
                TransportsResponse(
                    transports = connections.policy().toDtoList(connections, hubConfigured, network),
                    network = network.name.lowercase(),
                    methods = methodDtos(),
                    selected = connections.plans().firstOrNull()?.selected
                )
            )
        }

        // Runtime scoring table: read here, write below (loopback only).
        get("/v1/transports/weights") {
            if (!authorize(call, database)) return@get
            call.respond(
                TransportWeightsResponse(
                    weights = connections.policy().weights(),
                    serverTime = System.currentTimeMillis()
                )
            )
        }

        put("/v1/transports/weights") {
            if (!authorize(call, database)) return@put
            if (loopbackOnlySetup && call.request.local.remoteHost !in LOOPBACK_HOSTS) {
                call.respond(HttpStatusCode.Forbidden, ErrorResponse("weights write only on loopback"))
                return@put
            }
            val body = call.receive<TransportWeightsUpdateRequest>()
            val next = connections.policy().updateWeights(
                methods = body.methods,
                stability = body.stability,
                metricTtlMs = body.metricTtlMs,
                fastThresholdBytesPerSec = body.fastThresholdBytesPerSec
            )
            database.setTransportWeights(next.toJson())
            call.respond(TransportWeightsResponse(weights = next, serverTime = System.currentTimeMillis()))
        }

        /** The decision per destination: chosen lane, candidates and scores. */
        get("/v1/transports/plan") {
            if (!authorize(call, database)) return@get
            call.respond(
                TransportPlansResponse(
                    plans = connections.plans(),
                    network = networkKind().name.lowercase()
                )
            )
        }

        /** Recent lane switches, so a "why did it change?" is answerable. */
        get("/v1/transports/history") {
            if (!authorize(call, database)) return@get
            val switches = connections.plans().associate { plan ->
                plan.deviceId to connections.selector().history(plan.deviceId)
            }
            call.respond(TransportHistoryResponse(switches = switches))
        }

        /** Heavy content parked until an unmetered lane is available. */
        get("/v1/transfers") {
            if (!authorize(call, database)) return@get
            val pending = heavyQueue?.pending() ?: emptyList()
            call.respond(
                PendingTransfersResponse(
                    transfers = pending.map {
                        PendingTransferDto(
                            opId = it.opId,
                            target = it.target,
                            appId = it.appId,
                            atenaId = it.atenaId,
                            sizeBytes = it.sizeBytes,
                            kind = it.kind,
                            reason = it.reason,
                            attempts = it.attempts,
                            createdAt = it.createdAt
                        )
                    },
                    heavyAllowed = gate?.heavyAllowed() ?: true
                )
            )
        }

        put("/v1/transports") {
            if (!authorize(call, database)) return@put
            if (loopbackOnlySetup && call.request.local.remoteHost !in LOOPBACK_HOSTS) {
                call.respond(HttpStatusCode.Forbidden, ErrorResponse("transports write only on loopback"))
                return@put
            }
            val body = call.receive<TransportsUpdateRequest>()
            connections.policy().apply(
                mapOf(
                    TransportPolicy.ID_LAN to body.lan,
                    TransportPolicy.ID_SYNC_P2P_LAN to body.sync_p2p_lan,
                    TransportPolicy.ID_AP_HOST to body.ap_host,
                    TransportPolicy.ID_AP_JOIN to body.ap_join,
                    TransportPolicy.ID_SYNC_P2P_AP to body.sync_p2p_ap,
                    TransportPolicy.ID_HUB_WIFI to body.hub_wifi,
                    TransportPolicy.ID_HUB_CELLULAR to body.hub_cellular,
                    TransportPolicy.ID_P2P_REMOTE to body.p2p_remote,
                    TransportPolicy.ID_WIFI_DIRECT to body.wifi_direct,
                    TransportPolicy.ID_BLUETOOTH to body.bluetooth
                )
            )
            connections.policy().persist(database)
            orchestrator.refreshHubLink()
            modules?.signal(DemandSource.CONFIG_CHANGED)
            modules?.restart("ap_auto")
            val network = networkKind()
            val hubConfigured = !database.hubUrl().isNullOrBlank() && !database.hubToken().isNullOrBlank()
            call.respond(
                TransportsResponse(
                    transports = connections.policy().toDtoList(connections, hubConfigured, network),
                    network = network.name.lowercase()
                )
            )
        }

        get("/v1/hub") {
            if (!authorize(call, database)) return@get
            val url = database.hubUrl().orEmpty()
            call.respond(
                HubConfigResponse(
                    url = url,
                    configured = url.isNotBlank() && !database.hubToken().isNullOrBlank()
                )
            )
        }

        put("/v1/hub") {
            if (!authorize(call, database)) return@put
            val body = call.receive<HubConfigRequest>()
            database.setHub(body.url, body.token)
            orchestrator.refreshHubLink()
            modules?.signal(DemandSource.HUB_CONFIG_CHANGED)
            onHubChanged?.invoke()
            val url = database.hubUrl().orEmpty()
            call.respond(HubConfigResponse(url = url, configured = url.isNotBlank()))
        }

        get("/api/v1/ping") {
            if (!authorize(call, database)) return@get
            call.respond(PingResponse(serverTime = System.currentTimeMillis()))
        }

        // Two-way reachability. The peer calls us back so both directions are
        // proven; a one-way ping cannot detect a blocked inbound firewall.
        post("/v1/peer/probe") {
            if (!authorize(call, database)) return@post
            val body = call.receive<ProbeRequest>()
            var reverseOk = false
            var reverseLatency = 0L
            if (body.reverse && body.fromHost.isNotBlank() && body.fromPort > 0 && probe != null) {
                val (ok, ms) = probe.callBack(
                    host = body.fromHost,
                    port = body.fromPort,
                    token = database.authToken()
                )
                reverseOk = ok
                reverseLatency = if (ok) ms else 0L
            }
            call.respond(
                ProbeResponse(
                    ok = true,
                    deviceId = database.deviceId(),
                    deviceName = config.deviceName,
                    serverTime = System.currentTimeMillis(),
                    reverseOk = reverseOk,
                    reverseLatencyMs = reverseLatency
                )
            )
        }

        get("/v1/ap/settings") {
            val onLoopback = call.request.local.remoteHost in LOOPBACK_HOSTS
            if (!onLoopback && !authorize(call, database)) return@get
            call.respond(
                ApSettingsResponse(
                    autoConnect = database.apAutoConnect(),
                    role = database.apRoleMode(),
                    effectiveRole = connections.policy().apEffectiveRole().orEmpty()
                )
            )
        }

        put("/v1/ap/settings") {
            if (call.request.local.remoteHost !in LOOPBACK_HOSTS) {
                call.respond(HttpStatusCode.Forbidden, ErrorResponse("ap settings only on loopback"))
                return@put
            }
            val body = call.receive<ApSettingsRequest>()
            body.auto_connect?.let { database.setApAutoConnect(it) }
            body.role?.let { database.setApRoleMode(it) }
            connections.policy().applyApRoleOverride(database.apRoleMode())
            modules?.restart("ap_auto")
            call.respond(
                ApSettingsResponse(
                    autoConnect = database.apAutoConnect(),
                    role = database.apRoleMode(),
                    effectiveRole = connections.policy().apEffectiveRole().orEmpty(),
                    message = "Configuração de AP salva"
                )
            )
        }

        // Credentials for the daemon-hosted private AP. Derived from the
        // pairing token + the two device ids, so both sides agree without
        // typing a password. Authenticated peers may read the PSK so they can
        // join in the reverse direction (PC joining a phone-hosted AP).
        get("/v1/ap") {
            val onLoopback = call.request.local.remoteHost in LOOPBACK_HOSTS
            if (!onLoopback && !authorize(call, database)) return@get
            val peerId = call.request.queryParameters["peer"].orEmpty()
            val creds = ApIdentity.derive(database.authToken(), database.deviceId(), peerId)
            val status = apManager?.status()
            val hosted = status != null && status.active &&
                status.role == ApManager.ROLE_HOST && status.ssid.isNotBlank()
            val ssid = if (hosted) status!!.ssid else creds.ssid
            val host = status?.host?.takeIf { it.isNotBlank() } ?: ApManager.hostAddress()
            call.respond(
                ApInfoResponse(
                    implemented = apManager != null,
                    active = status?.active ?: false,
                    role = status?.role ?: ApManager.ROLE_NONE,
                    ssid = ssid,
                    psk = creds.psk,
                    hidden = creds.hidden,
                    host = host,
                    port = config.lanPort,
                    channel = status?.channel ?: 0,
                    reason = status?.reason.orEmpty(),
                    // Link carries token + PSK: loopback (host UI) only.
                    link = if (onLoopback) {
                        ApLink.build(creds, database.authToken(), host, config.lanPort, peerId)
                    } else {
                        ""
                    }
                )
            )
        }

        post("/v1/ap/up") {
            if (call.request.local.remoteHost !in LOOPBACK_HOSTS) {
                call.respond(HttpStatusCode.Forbidden, ErrorResponse("ap control only on loopback"))
                return@post
            }
            if (apManager == null) {
                call.respond(HttpStatusCode.NotImplemented, ErrorResponse("AP local não implementado nesta plataforma"))
                return@post
            }
            val peerId = call.request.queryParameters["peer"].orEmpty()
            val channel = call.request.queryParameters["channel"]?.toIntOrNull()
            val creds = ApIdentity.derive(database.authToken(), database.deviceId(), peerId)
            val status = apManager.up(creds, channel)
            call.respond(status)
        }

        post("/v1/ap/down") {
            if (call.request.local.remoteHost !in LOOPBACK_HOSTS) {
                call.respond(HttpStatusCode.Forbidden, ErrorResponse("ap control only on loopback"))
                return@post
            }
            if (apManager == null) {
                call.respond(HttpStatusCode.NotImplemented, ErrorResponse("AP local não implementado nesta plataforma"))
                return@post
            }
            call.respond(apManager.down())
        }

        // The reverse direction: we join the AP the peer hosts.
        post("/v1/ap/join") {
            if (call.request.local.remoteHost !in LOOPBACK_HOSTS) {
                call.respond(HttpStatusCode.Forbidden, ErrorResponse("ap control only on loopback"))
                return@post
            }
            if (apManager == null) {
                call.respond(HttpStatusCode.NotImplemented, ErrorResponse("AP local não implementado nesta plataforma"))
                return@post
            }
            val body = call.receive<ApJoinRequest>()
            call.respond(apManager.join(body.ssid, body.psk))
        }

        post("/api/v1/sync") {
            if (!authorize(call, database)) return@post
            val request = call.receive<SyncRequest>()
            val response = orchestrator.handleLocalSync(request, fromPeer = !loopbackOnlySetup)
            call.respond(response)
        }

        post("/v1/streams/jotter/sync") {
            if (!authorize(call, database)) return@post
            val request = call.receive<SyncRequest>()
            val response = orchestrator.handleLocalSync(request, fromPeer = !loopbackOnlySetup)
            call.respond(response)
        }

        post("/v1/streams/agenda/sync") {
            if (!authorize(call, database)) return@post
            val request = call.receive<AgendaSyncRequest>()
            call.respond(orchestrator.handleAgendaSync(request, fromPeer = !loopbackOnlySetup))
        }

        post("/api/v1/tools/agenda/sync") {
            if (!authorize(call, database)) return@post
            val request = call.receive<AgendaSyncRequest>()
            call.respond(orchestrator.handleAgendaSync(request, fromPeer = !loopbackOnlySetup))
        }

        post("/v1/streams/agenda-timers/sync") {
            if (!authorize(call, database)) return@post
            val request = call.receive<AgendaTimerSyncRequest>()
            call.respond(orchestrator.handleAgendaTimersSync(request, fromPeer = !loopbackOnlySetup))
        }

        post("/api/v1/tools/agenda/timers/sync") {
            if (!authorize(call, database)) return@post
            val request = call.receive<AgendaTimerSyncRequest>()
            call.respond(orchestrator.handleAgendaTimersSync(request, fromPeer = !loopbackOnlySetup))
        }

        // --- Universal bus (v0): instances / markers / devices / events / messaging ---

        post("/v1/instances") {
            if (!authorize(call, database)) return@post
            if (call.request.local.remoteHost !in LOOPBACK_HOSTS) {
                call.respond(HttpStatusCode.Forbidden, ErrorResponse("register_instance only on loopback"))
                return@post
            }
            val body = call.receive<RegisterInstanceRequest>()
            call.respond(instances.register(body))
        }

        get("/v1/instances") {
            if (!authorize(call, database)) return@get
            call.respond(InstancesListResponse(instances = instances.listLocal()))
        }

        get("/v1/instances/{id}") {
            if (!authorize(call, database)) return@get
            val id = call.parameters["id"].orEmpty()
            val found = instances.get(id)
            if (found == null) {
                call.respond(HttpStatusCode.NotFound, ErrorResponse("instance not found"))
                return@get
            }
            call.respond(found)
        }

        put("/v1/instances/{id}/markers") {
            if (!authorize(call, database)) return@put
            if (call.request.local.remoteHost !in LOOPBACK_HOSTS) {
                call.respond(HttpStatusCode.Forbidden, ErrorResponse("set_markers only on loopback"))
                return@put
            }
            val id = call.parameters["id"].orEmpty()
            val body = call.receive<SetMarkersRequest>()
            val updated = instances.setMarkers(id, body.markers)
            if (updated == null) {
                call.respond(HttpStatusCode.NotFound, ErrorResponse("instance not found"))
                return@put
            }
            call.respond(updated)
        }

        delete("/v1/instances/{id}") {
            if (!authorize(call, database)) return@delete
            if (call.request.local.remoteHost !in LOOPBACK_HOSTS) {
                call.respond(HttpStatusCode.Forbidden, ErrorResponse("unregister only on loopback"))
                return@delete
            }
            val id = call.parameters["id"].orEmpty()
            if (!instances.remove(id)) {
                call.respond(HttpStatusCode.NotFound, ErrorResponse("instance not found"))
                return@delete
            }
            call.respond(OkResponse())
        }

        post("/v1/discover") {
            if (!authorize(call, database)) return@post
            val body = call.receive<DiscoverRequest>()
            call.respond(
                DiscoverResponse(
                    instances = instances.discover(
                        marker = body.marker,
                        deviceId = body.deviceId,
                        instanceId = body.instanceId,
                        includeRemote = body.includeRemote
                    )
                )
            )
        }

        get("/v1/discover") {
            if (!authorize(call, database)) return@get
            val marker = call.request.queryParameters["marker"].orEmpty()
            val deviceId = call.request.queryParameters["deviceId"].orEmpty()
            val instanceId = call.request.queryParameters["instanceId"].orEmpty()
            val includeRemote = call.request.queryParameters["includeRemote"]?.toBooleanStrictOrNull() ?: true
            call.respond(
                DiscoverResponse(
                    instances = instances.discover(
                        marker = marker,
                        deviceId = deviceId,
                        instanceId = instanceId,
                        includeRemote = includeRemote
                    )
                )
            )
        }

        get("/v1/devices") {
            if (!authorize(call, database)) return@get
            call.respond(
                DevicesResponse(
                    local = DeviceDto(
                        deviceId = database.deviceId(),
                        deviceName = config.deviceName,
                        host = "127.0.0.1",
                        port = config.loopbackPort,
                        lastSeenAt = System.currentTimeMillis(),
                        local = true
                    ),
                    peers = peers.all().map {
                        DeviceDto(
                            deviceId = it.deviceId,
                            deviceName = it.deviceName,
                            host = it.host,
                            port = it.port,
                            lastSeenAt = it.lastSeenAt,
                            local = false
                        )
                    }
                )
            )
        }

        get("/v1/events") {
            if (!authorize(call, database)) return@get
            if (call.request.local.remoteHost !in LOOPBACK_HOSTS) {
                call.respond(HttpStatusCode.Forbidden, ErrorResponse("events only on loopback"))
                return@get
            }
            val since = call.request.queryParameters["since"]?.toLongOrNull() ?: 0L
            val wait = call.request.queryParameters["wait"]?.toLongOrNull() ?: 20_000L
            val waitMs = wait.coerceIn(0L, 30_000L)
            if (waitMs <= 0L) {
                call.respond(EventsResponse(events = events.since(since), nextSince = events.nextSince()))
            } else {
                call.respond(events.poll(since, waitMs))
            }
        }

        get("/v1/grants") {
            if (!authorize(call, database)) return@get
            if (call.request.local.remoteHost !in LOOPBACK_HOSTS) {
                call.respond(HttpStatusCode.Forbidden, ErrorResponse("grants only on loopback"))
                return@get
            }
            val localInstanceId = call.request.queryParameters["localInstanceId"].orEmpty()
            call.respond(GrantsResponse(grants = messaging.listGrants(localInstanceId)))
        }

        post("/v1/grants") {
            if (!authorize(call, database)) return@post
            if (call.request.local.remoteHost !in LOOPBACK_HOSTS) {
                call.respond(HttpStatusCode.Forbidden, ErrorResponse("grants only on loopback"))
                return@post
            }
            val body = call.receive<GrantRequest>()
            runCatching { messaging.addGrant(body) }
                .onSuccess { call.respond(it) }
                .onFailure {
                    call.respond(HttpStatusCode.BadRequest, ErrorResponse(it.message ?: "grant failed"))
                }
        }

        delete("/v1/grants/{id}") {
            if (!authorize(call, database)) return@delete
            if (call.request.local.remoteHost !in LOOPBACK_HOSTS) {
                call.respond(HttpStatusCode.Forbidden, ErrorResponse("grants only on loopback"))
                return@delete
            }
            val id = call.parameters["id"].orEmpty()
            if (!messaging.revokeGrant(id)) {
                call.respond(HttpStatusCode.NotFound, ErrorResponse("grant not found"))
                return@delete
            }
            call.respond(OkResponse())
        }

        post("/v1/bus/send") {
            if (!authorize(call, database)) return@post
            if (call.request.local.remoteHost !in LOOPBACK_HOSTS) {
                call.respond(HttpStatusCode.Forbidden, ErrorResponse("send only on loopback"))
                return@post
            }
            val body = call.receive<SendMessageRequest>()
            runCatching { messaging.send(body) }
                .onSuccess { call.respond(it) }
                .onFailure {
                    call.respond(HttpStatusCode.BadRequest, ErrorResponse(it.message ?: "send failed"))
                }
        }

        post("/v1/bus/broadcast") {
            if (!authorize(call, database)) return@post
            if (call.request.local.remoteHost !in LOOPBACK_HOSTS) {
                call.respond(HttpStatusCode.Forbidden, ErrorResponse("broadcast only on loopback"))
                return@post
            }
            val body = call.receive<BroadcastRequest>()
            runCatching { messaging.broadcast(body) }
                .onSuccess { call.respond(it) }
                .onFailure {
                    call.respond(HttpStatusCode.BadRequest, ErrorResponse(it.message ?: "broadcast failed"))
                }
        }

        get("/v1/bus/inbox") {
            if (!authorize(call, database)) return@get
            if (call.request.local.remoteHost !in LOOPBACK_HOSTS) {
                call.respond(HttpStatusCode.Forbidden, ErrorResponse("inbox only on loopback"))
                return@get
            }
            val toInstanceId = call.request.queryParameters["toInstanceId"].orEmpty()
            if (toInstanceId.isBlank()) {
                call.respond(HttpStatusCode.BadRequest, ErrorResponse("toInstanceId required"))
                return@get
            }
            val after = call.request.queryParameters["after"].orEmpty()
            val limit = call.request.queryParameters["limit"]?.toIntOrNull() ?: 100
            call.respond(
                MessagesResponse(messages = messaging.pullInbox(toInstanceId, after, limit))
            )
        }

        post("/v1/bus/ack") {
            if (!authorize(call, database)) return@post
            if (call.request.local.remoteHost !in LOOPBACK_HOSTS) {
                call.respond(HttpStatusCode.Forbidden, ErrorResponse("ack only on loopback"))
                return@post
            }
            val id = call.request.queryParameters["id"].orEmpty().ifBlank {
                call.receive<AckMessageRequest>().id
            }
            if (!messaging.ack(id)) {
                call.respond(HttpStatusCode.NotFound, ErrorResponse("message not found"))
                return@post
            }
            call.respond(OkResponse())
        }

        post("/v1/bus/deliver") {
            if (!authorize(call, database)) return@post
            val body = call.receive<MessageDto>()
            if (!messaging.acceptRemoteDelivery(body)) {
                call.respond(HttpStatusCode.Forbidden, ErrorResponse("delivery rejected"))
                return@post
            }
            call.respond(OkResponse())
        }

        // --- clipboard ------------------------------------------------------
        // Peers pull what they have not seen (cursor = sync_seq) and publish
        // what they copied. Binary payloads are two separate hops so a 20 MB
        // image never goes through JSON.

        get("/v1/clipboard") {
            if (!authorize(call, database)) return@get
            demand("clipboard")
            val service = clipboard
            if (service == null) {
                call.respond(HttpStatusCode.NotImplemented, ErrorResponse("clipboard disabled"))
                return@get
            }
            val since = call.request.queryParameters["since"]?.toLongOrNull() ?: 0L
            val limit = (call.request.queryParameters["limit"]?.toIntOrNull() ?: 200)
                .coerceIn(1, 500)
            call.respond(service.listSince(since, limit))
        }

        post("/v1/clipboard/publish") {
            if (!authorize(call, database)) return@post
            demand("clipboard")
            val service = clipboard
            if (service == null) {
                call.respond(HttpStatusCode.NotImplemented, ErrorResponse("clipboard disabled"))
                return@post
            }
            val body = call.receive<ClipboardItemDto>()
            val response = service.publish(body)
            // Only our own copies are forwarded: an item that arrived from a
            // peer is already there and forwarding it would echo forever.
            if (response.stored && response.item.originDeviceId == database.deviceId()) {
                onClipboardPublished?.invoke(response.item)
            } else if (response.stored && clipboardApplier != null && config.clipboardAutoApply) {
                // A peer pushed this item. Apply it right away instead of
                // waiting for the pull loop: the peer may not be able to reach
                // us back (firewall, NAT, AP isolation) while the push itself
                // already arrived.
                val applied = runCatching { clipboardApplier.applyRemote(response.item) }
                    .getOrDefault(false)
                if (applied) service.markApplied(response.item.itemId)
            }
            call.respond(response)
        }

        post("/v1/clipboard/applied") {
            if (!authorize(call, database)) return@post
            demand("clipboard")
            val service = clipboard
            if (service == null) {
                call.respond(HttpStatusCode.NotImplemented, ErrorResponse("clipboard disabled"))
                return@post
            }
            val itemId = call.request.queryParameters["itemId"].orEmpty()
            if (itemId.isBlank()) {
                call.respond(HttpStatusCode.BadRequest, ErrorResponse("itemId required"))
                return@post
            }
            service.markApplied(itemId)
            call.respond(OkResponse())
        }

        get("/v1/clipboard/state") {
            if (!authorize(call, database)) return@get
            if (call.request.local.remoteHost !in LOOPBACK_HOSTS) {
                call.respond(HttpStatusCode.Forbidden, ErrorResponse("state only on loopback"))
                return@get
            }
            demand("clipboard")
            val service = clipboard
            if (service == null) {
                call.respond(ClipboardStateResponse(enabled = false))
                return@get
            }
            call.respond(service.stats())
        }

        put("/v1/clipboard/pause") {
            if (!authorize(call, database)) return@put
            if (call.request.local.remoteHost !in LOOPBACK_HOSTS) {
                call.respond(HttpStatusCode.Forbidden, ErrorResponse("pause only on loopback"))
                return@put
            }
            demand("clipboard")
            val service = clipboard
            if (service == null) {
                call.respond(HttpStatusCode.NotImplemented, ErrorResponse("clipboard disabled"))
                return@put
            }
            val body = call.receive<ClipboardPauseRequest>()
            service.setPaused(body.paused)
            call.respond(service.stats())
        }

        post("/v1/clipboard/reapply") {
            if (!authorize(call, database)) return@post
            if (call.request.local.remoteHost !in LOOPBACK_HOSTS) {
                call.respond(HttpStatusCode.Forbidden, ErrorResponse("reapply only on loopback"))
                return@post
            }
            demand("clipboard")
            val itemId = call.request.queryParameters["itemId"].orEmpty()
            val item = clipboard?.find(itemId)
            if (item == null) {
                call.respond(HttpStatusCode.NotFound, ErrorResponse("item not found"))
                return@post
            }
            val applied = clipboardApplier?.applyRemote(item) ?: false
            if (applied) clipboard?.markApplied(item.itemId)
            call.respond(ClipboardApplyResponse(applied = applied))
        }

        post("/v1/clipboard/clear") {
            if (!authorize(call, database)) return@post
            if (call.request.local.remoteHost !in LOOPBACK_HOSTS) {
                call.respond(HttpStatusCode.Forbidden, ErrorResponse("clear only on loopback"))
                return@post
            }
            demand("clipboard")
            clipboard?.clear()
            call.respond(OkResponse())
        }

        // --- notifications --------------------------------------------------
        // System notifications mirrored display-only between peers. Full title
        // + body travel inline; there is no remote dismiss/reply.

        get("/v1/notifications") {
            if (!authorize(call, database)) return@get
            demand("notifications")
            val service = notifications
            if (service == null) {
                call.respond(HttpStatusCode.NotImplemented, ErrorResponse("notifications disabled"))
                return@get
            }
            val since = call.request.queryParameters["since"]?.toLongOrNull() ?: 0L
            val limit = (call.request.queryParameters["limit"]?.toIntOrNull() ?: 200)
                .coerceIn(1, 500)
            call.respond(service.listSince(since, limit))
        }

        post("/v1/notifications/publish") {
            if (!authorize(call, database)) return@post
            demand("notifications")
            val service = notifications
            if (service == null) {
                call.respond(HttpStatusCode.NotImplemented, ErrorResponse("notifications disabled"))
                return@post
            }
            val body = call.receive<NotificationItemDto>()
            val response = service.publish(body)
            if (response.stored && response.item.originDeviceId == database.deviceId()) {
                onNotificationPublished?.invoke(response.item)
            } else if (response.stored && notificationApplier != null && config.notificationsAutoApply) {
                val applied = runCatching { notificationApplier.applyRemote(response.item) }
                    .getOrDefault(false)
                if (applied) service.markApplied(response.item.itemId)
            }
            call.respond(response)
        }

        get("/v1/notifications/state") {
            if (!authorize(call, database)) return@get
            if (call.request.local.remoteHost !in LOOPBACK_HOSTS) {
                call.respond(HttpStatusCode.Forbidden, ErrorResponse("state only on loopback"))
                return@get
            }
            demand("notifications")
            val service = notifications
            if (service == null) {
                call.respond(NotificationStateResponse(enabled = false))
                return@get
            }
            call.respond(
                service.stats().copy(
                    capture = config.notificationsCapture,
                    apply = config.notificationsAutoApply
                )
            )
        }

        put("/v1/notifications/pause") {
            if (!authorize(call, database)) return@put
            if (call.request.local.remoteHost !in LOOPBACK_HOSTS) {
                call.respond(HttpStatusCode.Forbidden, ErrorResponse("pause only on loopback"))
                return@put
            }
            demand("notifications")
            val service = notifications
            if (service == null) {
                call.respond(HttpStatusCode.NotImplemented, ErrorResponse("notifications disabled"))
                return@put
            }
            val body = call.receive<NotificationPauseRequest>()
            service.setPaused(body.paused)
            call.respond(service.stats())
        }

        post("/v1/notifications/reapply") {
            if (!authorize(call, database)) return@post
            if (call.request.local.remoteHost !in LOOPBACK_HOSTS) {
                call.respond(HttpStatusCode.Forbidden, ErrorResponse("reapply only on loopback"))
                return@post
            }
            demand("notifications")
            val itemId = call.request.queryParameters["itemId"].orEmpty()
            val item = notifications?.find(itemId)
            if (item == null) {
                call.respond(HttpStatusCode.NotFound, ErrorResponse("item not found"))
                return@post
            }
            val applied = notificationApplier?.applyRemote(item) ?: false
            if (applied) notifications?.markApplied(item.itemId)
            call.respond(NotificationApplyResponse(applied = applied))
        }

        post("/v1/notifications/clear") {
            if (!authorize(call, database)) return@post
            if (call.request.local.remoteHost !in LOOPBACK_HOSTS) {
                call.respond(HttpStatusCode.Forbidden, ErrorResponse("clear only on loopback"))
                return@post
            }
            demand("notifications")
            notifications?.clear()
            call.respond(OkResponse())
        }

        post("/v1/blobs") {
            if (!authorize(call, database)) return@post
            val store = blobStore
            if (store == null) {
                call.respond(HttpStatusCode.NotImplemented, ErrorResponse("blobs disabled"))
                return@post
            }
            val announced = call.request.header("X-Atena-Sha256").orEmpty()
            val stored = runCatching {
                val id = store.putStream(call.receiveChannel().toInputStream(), announced).getOrThrow()
                id to store.size(id)
            }
            stored
                .onSuccess { (id, size) ->
                    if (size <= 0L) {
                        store.remove(id)
                        call.respond(HttpStatusCode.BadRequest, ErrorResponse("empty body"))
                        return@onSuccess
                    }
                    store.collect()
                    call.respond(BlobUploadResponse(id = id, sizeBytes = size))
                }
                .onFailure {
                    call.respond(HttpStatusCode.BadRequest, ErrorResponse(it.message ?: "blob rejected"))
                }
        }

        get("/v1/blobs/{id}") {
            if (!authorize(call, database)) return@get
            val store = blobStore
            if (store == null) {
                call.respond(HttpStatusCode.NotImplemented, ErrorResponse("blobs disabled"))
                return@get
            }
            val id = call.parameters["id"].orEmpty()
            val file = store.path(id)
            if (file == null) {
                call.respond(HttpStatusCode.NotFound, ErrorResponse("blob not found"))
                return@get
            }
            call.respondFile(file.toFile())
        }
    }
}

private val LOOPBACK_HOSTS = setOf("127.0.0.1", "localhost", "::1", "0:0:0:0:0:0:0:1")

internal suspend fun authorize(call: io.ktor.server.application.ApplicationCall, database: Database): Boolean {
    val header = call.request.header(io.ktor.http.HttpHeaders.Authorization).orEmpty()
    val token = when {
        header.startsWith("Bearer ", ignoreCase = true) -> header.removePrefix("Bearer ").trim()
        else -> call.request.header("X-Atena-Token")?.trim().orEmpty()
    }
    if (!database.tokenMatches(token)) {
        call.respond(HttpStatusCode.Unauthorized, ErrorResponse("invalid or missing token"))
        return false
    }
    return true
}
