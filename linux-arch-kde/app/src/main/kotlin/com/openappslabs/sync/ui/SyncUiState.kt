/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Atena Sync
 */

package com.openappslabs.sync.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class MasterSection { Dashboard, Sync, Clipboard, Notifications, Apps }

enum class DashboardTab { Overview }

enum class SyncTab { Devices, Requests, Manual, Transports }

enum class ClipboardTab { History }

enum class NotificationsTab { History }

enum class AppsTab { Connected, Streams }

class SyncUiState(
    private val api: ApiClient = ApiClient(),
    private val scope: CoroutineScope
) {
    var master by mutableStateOf(MasterSection.Dashboard)
    var dashboardTab by mutableStateOf(DashboardTab.Overview)
    var syncTab by mutableStateOf(SyncTab.Devices)
    var clipboardTab by mutableStateOf(ClipboardTab.History)
    var notificationsTab by mutableStateOf(NotificationsTab.History)
    var appsTab by mutableStateOf(AppsTab.Connected)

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

    private var pollJob: Job? = null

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

    fun linkDevice(deviceId: String) = runAction { api.pairRequest(deviceId) }

    fun acceptOffer(deviceId: String) = runAction { api.pairAccept(deviceId) }

    fun rejectOffer(deviceId: String) = runAction { api.pairReject(deviceId) }

    fun startAp() = runAction {
        val status = api.apUp(apPeerId)
        PairActionResponse(
            ok = status.active,
            message = status.reason.ifBlank {
                if (status.active) "AP ativo: ${status.ssid} · canal ${status.channel} · ${status.host}"
                else "AP não subiu"
            }
        )
    }

    fun stopAp() = runAction {
        val status = api.apDown()
        PairActionResponse(ok = !status.active, message = "AP parado")
    }

    /** Feedback for UI-only actions (copy). */
    fun notify(message: String) {
        actionMessage = message
    }

    fun applyManualToken() = runAction {
        val result = api.setToken(manualToken)
        if (result.ok) {
            api.token = manualToken.trim()
            setup = api.setup()
        }
        PairActionResponse(ok = result.ok, message = result.message)
    }

    fun setTransport(id: String, enabled: Boolean) = runAction {
        val body = when (id) {
            "lan" -> TransportsUpdateRequest(lan = enabled)
            "hub_wifi" -> TransportsUpdateRequest(hub_wifi = enabled)
            "hub_cellular" -> TransportsUpdateRequest(hub_cellular = enabled)
            "wifi_direct" -> TransportsUpdateRequest(wifi_direct = enabled)
            "bluetooth" -> TransportsUpdateRequest(bluetooth = enabled)
            else -> TransportsUpdateRequest()
        }
        transports = api.setTransports(body)
        PairActionResponse(ok = true, message = "transportes atualizados")
    }

    fun applyHub() = runAction {
        hub = api.setHub(hubUrlDraft.trim(), hubTokenDraft.trim())
        PairActionResponse(
            ok = hub.configured || hubUrlDraft.isBlank(),
            message = if (hub.configured) "hub configurado" else "hub limpo / incompleto"
        )
    }

    fun setClipboardPaused(paused: Boolean) = runAction {
        clipboardState = api.setClipboardPaused(paused)
        PairActionResponse(
            ok = clipboardState.paused == paused,
            message = if (paused) "clipboard pausado" else "clipboard ativo"
        )
    }

    fun reapplyClipboard(itemId: String) = runAction {
        val result = api.reapplyClipboard(itemId)
        PairActionResponse(
            ok = result.applied,
            message = if (result.applied) "item reaplicado" else "não foi possível reaplicar"
        )
    }

    fun clearClipboard() = runAction {
        val result = api.clearClipboard()
        PairActionResponse(ok = result.ok, message = "histórico limpo")
    }

    fun setNotificationPaused(paused: Boolean) = runAction {
        notificationState = api.setNotificationPaused(paused)
        PairActionResponse(
            ok = notificationState.paused == paused,
            message = if (paused) "notificações pausadas" else "notificações ativas"
        )
    }

    fun reapplyNotification(itemId: String) = runAction {
        val result = api.reapplyNotification(itemId)
        PairActionResponse(
            ok = result.applied,
            message = if (result.applied) "notificação reexibida" else "não foi possível reexibir"
        )
    }

    fun clearNotifications() = runAction {
        val result = api.clearNotifications()
        PairActionResponse(ok = result.ok, message = "histórico limpo")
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
