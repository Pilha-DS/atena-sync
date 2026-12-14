/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Atena Sync
 */

package com.openappslabs.sync.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.openappslabs.sync.ui.theme.ThemeMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.prefs.Preferences

/** Top-level destinations. Notifications and Apps stay reachable as their own pages. */
enum class Destination { Home, Devices, Clipboard, Notifications, Apps, Settings }

/** Secondary pages opened from Dispositivos. */
enum class DevicesRoute { List, Requests, Detail }

/** Secondary pages opened from Ajustes. */
enum class SettingsRoute {
    Root, Transports, PrivateNetwork, LocalService, Diagnostics, Appearance, About
}

class SyncUiState(
    private val api: ApiClient = ApiClient(),
    private val scope: CoroutineScope
) {
    private val prefs = Preferences.userRoot().node("com.openappslabs.sync.ui")

    var destination by mutableStateOf(Destination.Home)
        private set
    var devicesRoute by mutableStateOf(DevicesRoute.List)
    var settingsRoute by mutableStateOf(SettingsRoute.Root)
    var selectedDeviceId by mutableStateOf<String?>(null)

    var themeMode by mutableStateOf(
        prefs.get("theme", ThemeMode.System.name).let {
            runCatching { ThemeMode.valueOf(it) }.getOrDefault(ThemeMode.System)
        }
    )
        private set

    var status by mutableStateOf(StatusResponse())
        private set
    var pair by mutableStateOf(PairStatusResponse())
        private set
    var history by mutableStateOf(SyncHistoryResponse())
        private set
    var transports by mutableStateOf(TransportsResponse())
        private set
    var plans by mutableStateOf(TransportPlansResponse())
        private set
    var instances by mutableStateOf(InstancesListResponse())
        private set
    var setup by mutableStateOf(SetupResponse())
        private set
    var hub by mutableStateOf(HubConfigResponse())
        private set
    var ap by mutableStateOf(ApInfoResponse())
        private set
    var apSettings by mutableStateOf(ApSettingsResponse())
        private set
    var clipboardItems by mutableStateOf(ClipboardItemsResponse())
        private set
    var clipboardState by mutableStateOf(ClipboardStateResponse())
        private set
    var notificationItems by mutableStateOf(NotificationItemsResponse())
        private set
    var notificationState by mutableStateOf(NotificationStateResponse())
        private set
    /** Paired device whose derived AP credentials we are showing. */
    var apPeerId by mutableStateOf("")

    var daemonOnline by mutableStateOf(false)
        private set
    var errorMessage by mutableStateOf<String?>(null)
        private set
    var actionMessage by mutableStateOf<String?>(null)
        private set
    var busy by mutableStateOf(false)
        private set

    var manualToken by mutableStateOf("")
    var hubUrlDraft by mutableStateOf("")
    var hubTokenDraft by mutableStateOf("")

    /** Clipboard list controls (client-side: the daemon returns the page as-is). */
    var clipboardQuery by mutableStateOf("")
    var clipboardKind by mutableStateOf("all")
    /** Token of this device is masked until the operator asks to see it. */
    var tokenRevealed by mutableStateOf(false)
    /** "Vincular dispositivo" dialog, reachable from any screen. */
    var pairingOpen by mutableStateOf(false)
    /** "Configuração avançada" disclosure on the private network page. */
    var advancedNetworkOpen by mutableStateOf(false)
    /** Route-scoring details disclosure on the transports page. */
    var routeDetailsOpen by mutableStateOf(false)

    private var pollJob: Job? = null

    // --- derived state ---------------------------------------------------

    val pendingRequestCount: Int get() = pair.inbox.size

    val connectedPeers: List<PeerDto>
        get() {
            val liveIds = status.links.filter { it.available }.mapNotNull { it.peerDeviceId }.toSet()
            return pair.pairedDevices.filter { it.deviceId in liveIds }
        }

    val lastSyncAt: Long
        get() = maxOf(
            history.samples.maxOfOrNull { it.t } ?: 0L,
            status.streams.maxOfOrNull { it.lastSyncAt } ?: 0L
        )

    val activeLinks: List<LinkDto> get() = status.links.filter { it.available }

    val primaryLink: LinkDto? get() = activeLinks.maxByOrNull { it.score }

    val selectedPeer: PeerDto?
        get() = selectedDeviceId?.let { id ->
            pair.pairedDevices.firstOrNull { it.deviceId == id }
                ?: pair.nearby.firstOrNull { it.deviceId == id }
        }

    fun linkFor(deviceId: String): LinkDto? =
        status.links.filter { it.peerDeviceId == deviceId }.maxByOrNull { it.score }

    fun isOnline(deviceId: String): Boolean = linkFor(deviceId)?.available == true

    val filteredClipboard: List<ClipboardItemDto>
        get() {
            val query = clipboardQuery.trim()
            return clipboardItems.items.asReversed().filter { item ->
                val kindOk = when (clipboardKind) {
                    "all" -> true
                    "files" -> item.kind == "files" || item.kind == "file"
                    else -> item.kind == clipboardKind
                }
                if (!kindOk) return@filter false
                if (query.isEmpty()) return@filter true
                val haystack = buildString {
                    append(item.text)
                    append(' ')
                    append(item.fileName)
                    append(' ')
                    append(item.originName)
                }
                haystack.contains(query, ignoreCase = true)
            }
        }

    // --- navigation ------------------------------------------------------

    fun open(next: Destination) {
        destination = next
        when (next) {
            Destination.Devices -> devicesRoute = DevicesRoute.List
            Destination.Settings -> settingsRoute = SettingsRoute.Root
            else -> Unit
        }
    }

    fun openSettings(route: SettingsRoute) {
        destination = Destination.Settings
        settingsRoute = route
    }

    fun openDevice(deviceId: String) {
        selectedDeviceId = deviceId
        devicesRoute = DevicesRoute.Detail
        destination = Destination.Devices
    }

    fun backFromDevice() {
        devicesRoute = DevicesRoute.List
    }

    fun applyThemeMode(mode: ThemeMode) {
        themeMode = mode
        prefs.put("theme", mode.name)
    }

    // --- lifecycle -------------------------------------------------------

    fun start() {
        pollJob?.cancel()
        pollJob = scope.launch {
            while (isActive) {
                refresh()
                delay(2_500)
            }
        }
    }

    fun stop() {
        pollJob?.cancel()
        pollJob = null
    }

    suspend fun refresh() {
        withContext(Dispatchers.IO) {
            runCatching {
                val s = api.setup()
                api.token = s.token
                setup = s
                status = api.status()
                pair = api.pairStatus()
                history = api.syncHistory()
                transports = runCatching { api.transports() }.getOrDefault(TransportsResponse())
                plans = runCatching { api.plans() }.getOrDefault(TransportPlansResponse())
                instances = runCatching { api.instances() }.getOrDefault(InstancesListResponse())
                hub = runCatching { api.hub() }.getOrDefault(HubConfigResponse())
                if (hubUrlDraft.isBlank()) hubUrlDraft = hub.url
                val apPeer = apPeerId.ifBlank { pair.pairedDevices.firstOrNull()?.deviceId.orEmpty() }
                apPeerId = apPeer
                ap = runCatching { api.ap(apPeer) }.getOrDefault(ApInfoResponse())
                apSettings = runCatching { api.apSettings() }.getOrDefault(ApSettingsResponse())
                clipboardItems = runCatching { api.clipboard(0L, 200) }
                    .getOrDefault(ClipboardItemsResponse())
                clipboardState = runCatching { api.clipboardState() }
                    .getOrDefault(ClipboardStateResponse())
                notificationItems = runCatching { api.notifications(0L, 200) }
                    .getOrDefault(NotificationItemsResponse())
                notificationState = runCatching { api.notificationState() }
                    .getOrDefault(NotificationStateResponse())
                daemonOnline = true
                errorMessage = null
            }.onFailure {
                daemonOnline = false
                errorMessage = it.message ?: "daemon offline"
            }
        }
    }

    // --- actions ---------------------------------------------------------

    fun linkDevice(deviceId: String) = runAction { api.pairRequest(deviceId) }

    fun acceptOffer(deviceId: String) = runAction { api.pairAccept(deviceId) }

    fun rejectOffer(deviceId: String) = runAction { api.pairReject(deviceId) }

    fun startAp() = runAction {
        val status = api.apUp(apPeerId)
        PairActionResponse(
            ok = status.active,
            message = status.reason.ifBlank {
                if (status.active) "Rede privada ativa: ${status.ssid} · canal ${status.channel}"
                else "Não foi possível hospedar a rede"
            }
        )
    }

    fun stopAp() = runAction {
        val status = api.apDown()
        PairActionResponse(ok = !status.active, message = "Rede privada encerrada")
    }

    fun setApAutoConnect(enabled: Boolean) = runAction {
        val response = api.setApSettings(ApSettingsRequest(auto_connect = enabled))
        apSettings = response
        PairActionResponse(
            ok = true,
            message = if (enabled) "Conexão automática do AP ligada" else "Conexão automática do AP desligada"
        )
    }

    fun setApRoleMode(role: String) = runAction {
        val response = api.setApSettings(ApSettingsRequest(role = role))
        apSettings = response
        PairActionResponse(ok = true, message = "Papel do AP atualizado")
    }

    /**
     * Restarts the daemon process. The GUI keeps running: only the loopback
     * service goes away for a few seconds, and [refresh] reconnects on its own.
     */
    fun restartDaemon() = runAction {
        val result = DaemonControl.restart()
        PairActionResponse(
            ok = result.isSuccess,
            message = result.getOrElse { it.message ?: "falha ao reiniciar o daemon" }
        )
    }

    /** Feedback for UI-only actions (copy). */
    fun notify(message: String) {
        actionMessage = message
    }

    fun clearActionMessage() {
        actionMessage = null
    }

    fun applyManualToken() = runAction {
        val result = api.setToken(manualToken)
        if (result.ok) {
            api.token = manualToken.trim()
            setup = api.setup()
        }
        PairActionResponse(
            ok = result.ok,
            message = if (result.ok) "Token aplicado" else "Não foi possível aplicar o token"
        )
    }

    fun setTransport(id: String, enabled: Boolean) = runAction {
        val body = when (id) {
            "lan" -> TransportsUpdateRequest(lan = enabled)
            "sync_p2p_lan" -> TransportsUpdateRequest(sync_p2p_lan = enabled)
            "ap_host" -> TransportsUpdateRequest(ap_host = enabled)
            "ap_join" -> TransportsUpdateRequest(ap_join = enabled)
            "sync_p2p_ap" -> TransportsUpdateRequest(sync_p2p_ap = enabled)
            "hub_wifi" -> TransportsUpdateRequest(hub_wifi = enabled)
            "hub_cellular" -> TransportsUpdateRequest(hub_cellular = enabled)
            "p2p_remote" -> TransportsUpdateRequest(p2p_remote = enabled)
            "wifi_direct" -> TransportsUpdateRequest(wifi_direct = enabled)
            "bluetooth" -> TransportsUpdateRequest(bluetooth = enabled)
            else -> TransportsUpdateRequest()
        }
        transports = api.setTransports(body)
        PairActionResponse(ok = true, message = "${humanTransport(id)} atualizado")
    }

    fun applyHub() = runAction {
        hub = api.setHub(hubUrlDraft.trim(), hubTokenDraft.trim())
        PairActionResponse(
            ok = hub.configured || hubUrlDraft.isBlank(),
            message = if (hub.configured) "Hub configurado" else "Hub limpo ou incompleto"
        )
    }

    fun setClipboardPaused(paused: Boolean) = runAction {
        clipboardState = api.setClipboardPaused(paused)
        PairActionResponse(
            ok = clipboardState.paused == paused,
            message = if (paused) "Clipboard pausado" else "Clipboard ativo"
        )
    }

    fun reapplyClipboard(itemId: String) = runAction {
        val result = api.reapplyClipboard(itemId)
        PairActionResponse(
            ok = result.applied,
            message = if (result.applied) "Item reaplicado" else "Não foi possível reaplicar"
        )
    }

    fun clearClipboard() = runAction {
        api.clearClipboard()
        PairActionResponse(ok = true, message = "Histórico do clipboard limpo")
    }

    /** Publishes the text currently on the system clipboard to the other devices. */
    fun sendSystemClipboard() {
        val text = readSystemClipboardText()
        if (text.isNullOrBlank()) {
            notify("Nada de texto no clipboard do sistema")
            return
        }
        runAction {
            val response = api.publishClipboard(
                ClipboardItemDto(
                    kind = "text",
                    text = text,
                    mimeType = "text/plain"
                )
            )
            PairActionResponse(
                ok = response.stored,
                message = if (response.stored) "Clipboard enviado" else "Nada novo para enviar"
            )
        }
    }

    fun copyText(text: String) {
        notify(if (writeSystemClipboardText(text)) "Copiado" else "Clipboard do sistema indisponível")
    }

    fun copyLocalToken() {
        copyText(setup.token)
    }

    fun setNotificationPaused(paused: Boolean) = runAction {
        notificationState = api.setNotificationPaused(paused)
        PairActionResponse(
            ok = notificationState.paused == paused,
            message = if (paused) "Notificações pausadas" else "Notificações ativas"
        )
    }

    fun reapplyNotification(itemId: String) = runAction {
        val result = api.reapplyNotification(itemId)
        PairActionResponse(
            ok = result.applied,
            message = if (result.applied) "Notificação reexibida" else "Não foi possível reexibir"
        )
    }

    fun clearNotifications() = runAction {
        api.clearNotifications()
        PairActionResponse(ok = true, message = "Histórico de notificações limpo")
    }

    private fun runAction(block: () -> PairActionResponse) {
        if (busy) return
        busy = true
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching(block).getOrElse {
                    PairActionResponse(ok = false, message = it.message ?: "erro")
                }
            }
            actionMessage = result.message
            busy = false
            refresh()
        }
    }
}
